"""Trains the fraud model: `uv run python -m fraud.train`, after fraud.training_set.

LightGBM learns from the train period, and the validation period says when to stop. The test
period is only scored, once training is over, so its metrics are an honest estimate. Each run
is tracked in a local MLflow store (data/mlflow.db): its parameters, the data's hash, its
metrics, and as artifacts the model, its metadata and its reference scores. `fraud.export`
releases a run's model to the risk service."""

import argparse
import hashlib
import json
import tempfile
from dataclasses import dataclass
from functools import cached_property
from pathlib import Path

import lightgbm as lgb
import mlflow
import numpy as np
import pyarrow as pa
import pyarrow.compute as pc
import pyarrow.parquet as pq
from risk import features

from fraud import evaluate, snapshots, sparkov, training_set
from fraud.training_set import DATA

SEED = 173
# Chosen on the validation period (README.md). Shallow trees because the top three contributions
# are computed for each payment, and their cost grows fast with depth. Classes are not
# reweighted, though fraud is rare: the cost curve needs the score to stay a probability.
PARAMS = {
    "objective": "binary",
    "metric": "average_precision",
    "learning_rate": 0.05,
    "num_leaves": 7,
    "min_data_in_leaf": 200,
    "feature_fraction": 0.8,
    "bagging_fraction": 0.8,
    "bagging_freq": 1,
    # The same data and seed must give the same model, whatever the machine's core count.
    "deterministic": True,
    "force_row_wise": True,
    "num_threads": 4,
    "verbosity": -1,
}
MAX_TREES = 2_000
PATIENCE = 100  # stop after this many trees without a better validation PR AUC
EXPERIMENT = "fraud"
STORE = f"sqlite:///{(DATA / 'mlflow.db').as_posix()}"


@dataclass(frozen=True)
class Fit:
    booster: lgb.Booster
    seed: int

    @cached_property
    def text(self) -> str:
        """The model as released: LightGBM's text format, up to its best tree."""
        return self.booster.model_to_string(num_iteration=self.booster.best_iteration)

    def predict(self, x: np.ndarray) -> np.ndarray:
        return self.booster.predict(x)

    def contributions(self, x: np.ndarray) -> np.ndarray:
        """Each feature's share of the score, in log-odds; the last column is the base."""
        return self.booster.predict(x, pred_contrib=True)


def fit(table: pa.Table, seed: int = SEED) -> Fit:
    built_with = (table.schema.metadata or {}).get(b"features", b"none").decode()
    if built_with != features.VERSION:
        raise ValueError(f"the training set has {built_with}, not {features.VERSION}: rebuild it")
    names = list(features.NAMES)
    train = lgb.Dataset(*matrix(table, "train"), feature_name=names)
    booster = lgb.train(
        {**PARAMS, "seed": seed},
        train,
        num_boost_round=MAX_TREES,
        valid_sets=[lgb.Dataset(*matrix(table, "validation"), reference=train)],
        callbacks=[lgb.early_stopping(PATIENCE, verbose=False)],
    )
    return Fit(booster, seed)


def matrix(table: pa.Table, split: str | None = None) -> tuple[np.ndarray, np.ndarray]:
    """A split's features, in features.NAMES order, and whether each row was fraud."""
    if split is not None:
        table = table.filter(pc.equal(table["split"], split))
    x = np.column_stack([table[name].to_numpy() for name in features.NAMES])
    return x, table["is_fraud"].to_numpy()


def data_hash(table: pa.Table) -> str:
    """SHA-256 of what a model learns from and is measured on, not of the Parquet file, whose
    bytes change with the library that wrote it."""
    digest = hashlib.sha256(json.dumps([features.VERSION, features.NAMES]).encode())
    for split in ("train", "validation", "test"):
        x, y = matrix(table, split)
        x[np.isnan(x)] = np.nan  # one NaN, whichever the CPU made
        digest.update(f"{split}:{len(y)}".encode())
        digest.update(x.astype("<f8").tobytes())
        digest.update(y.astype("u1").tobytes())
    return digest.hexdigest()


def reference_scores(fitted: Fit) -> list[dict]:
    """What the model, as trained, makes of some of the committed sample's snapshots. The risk
    service's tests hold the released artifact to these."""
    rows = sparkov.sample()
    # build() sorts by time, so match by id.
    table = training_set.build(rows)
    x, _ = matrix(table)
    scored = dict(
        zip(
            table["transaction_id"].to_pylist(),
            zip(fitted.predict(x), fitted.contributions(x), strict=True),
            strict=True,
        )
    )
    references = []
    for payer in sorted({t.payer for t in rows}):
        own = [t for t in rows if t.payer == payer]
        for i, (t, snapshot) in enumerate(zip(own, snapshots.of_payer(own), strict=True)):
            if t.is_fraud or i % 10 == 0:
                score, contributions = scored[t.id]
                shares = zip(features.NAMES, map(float, contributions[:-1]), strict=True)
                references.append(
                    {
                        "snapshot": snapshot,
                        "score": float(score),
                        "contributions": dict(shares),
                    }
                )
    return references


def main(argv: list[str] | None = None) -> str:
    """Returns the id of the run."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--training-set", type=Path, default=DATA / "training-set.parquet")
    parser.add_argument("--store", default=STORE)
    parser.add_argument("--seed", type=int, default=SEED)
    args = parser.parse_args(argv)

    table = pq.read_table(args.training_set)
    fitted = fit(table, args.seed)
    metrics = {}
    for split in ("validation", "test"):
        x, y = matrix(table, split)
        for name, value in evaluate.metrics(y, fitted.predict(x)).items():
            metrics[f"{split}_{name}"] = value
    metadata = {
        "features": features.VERSION,
        "feature_names": list(features.NAMES),
        "data_sha256": data_hash(table),
        "dataset_sha256": json.loads(table.schema.metadata[b"dataset_sha256"]),
        "seed": fitted.seed,
        "params": PARAMS,
        "trees": fitted.booster.best_iteration,
        "lightgbm": lgb.__version__,
        "metrics": metrics,
    }

    mlflow.set_tracking_uri(args.store)
    if mlflow.get_experiment_by_name(EXPERIMENT) is None:
        # Beside the store, not in the working directory.
        beside = Path(args.store.removeprefix("sqlite:///")).resolve().parent / "mlflow-artifacts"
        mlflow.create_experiment(EXPERIMENT, artifact_location=beside.as_uri())
    mlflow.set_experiment(EXPERIMENT)
    with mlflow.start_run() as run:
        mlflow.log_params(
            {
                **PARAMS,
                "max_trees": MAX_TREES,
                "patience": PATIENCE,
                **{k: metadata[k] for k in ("seed", "trees", "features", "data_sha256")},
            }
        )
        mlflow.log_metrics(metrics)
        with tempfile.TemporaryDirectory() as directory:
            for name, text in {
                "model.txt": fitted.text,
                "metadata.json": json.dumps(metadata, indent=2) + "\n",
                "reference-scores.json": json.dumps(reference_scores(fitted)) + "\n",
            }.items():
                # Bytes, not mlflow.log_text: it writes CRLF on Windows, and LightGBM can't
                # read a model whose line endings changed.
                (Path(directory) / name).write_bytes(text.encode())
            mlflow.log_artifacts(directory)
    for name, value in metrics.items():
        print(f"{name:<28}{value:.4f}")
    print(f"run {run.info.run_id}")
    return run.info.run_id


if __name__ == "__main__":
    main()
