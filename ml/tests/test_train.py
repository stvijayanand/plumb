"""Training: the same data and seed give the same model, and every run is tracked."""

import json

import mlflow
import numpy as np
import pyarrow as pa
import pyarrow.parquet as pq
import pytest
from risk import features

from fraud import train


def training_set(rows: int = 6_000, data_seed: int = 1) -> pa.Table:
    """Payments whose fraud is likelier the larger the amount, a fifth of them each in
    validation and test."""
    rng = np.random.default_rng(data_seed)
    columns = {name: rng.exponential(50, rows) for name in features.NAMES}
    columns["median_payment"][::7] = np.nan  # unknown, as a new payer's is
    fraud = rng.random(rows) < np.where(columns["amount"] > 100, 0.5, 0.02)
    split = np.repeat(["train", "validation", "test"], [rows * 3 // 5, rows // 5, rows // 5])
    return pa.table({"split": split, **columns, "is_fraud": fraud}).replace_schema_metadata(
        {"features": features.VERSION, "dataset_sha256": json.dumps({"made.csv": "up"})}
    )


@pytest.fixture(scope="module")
def store(tmp_path_factory) -> str:
    return f"sqlite:///{(tmp_path_factory.mktemp('store') / 'mlflow.db').as_posix()}"


@pytest.fixture(scope="module")
def run(tmp_path_factory, store):
    """One run of the training command, as tracked."""
    path = tmp_path_factory.mktemp("data") / "training-set.parquet"
    pq.write_table(training_set(), path)
    run_id = train.main(["--training-set", str(path), "--store", store])
    return mlflow.get_run(run_id)


def test_the_same_data_and_seed_give_the_same_model():
    table = training_set()
    assert train.fit(table).text == train.fit(table).text


def test_other_data_or_another_seed_gives_another_model():
    original = train.fit(training_set())
    assert train.fit(training_set(data_seed=2)).text != original.text
    assert train.fit(training_set(), seed=original.seed + 1).text != original.text


def test_the_data_hash_follows_the_data():
    assert train.data_hash(training_set()) == train.data_hash(training_set())
    assert train.data_hash(training_set()) != train.data_hash(training_set(data_seed=2))


def test_a_run_is_tracked_with_its_parameters_data_hash_metrics_and_artifact(run):
    assert run.data.params["seed"] == str(train.SEED)
    assert run.data.params["learning_rate"] == str(train.PARAMS["learning_rate"])
    assert run.data.params["data_sha256"] == train.data_hash(training_set())
    # The amount gives fraud away here, so the model must beat a random ranking by far.
    assert run.data.metrics["test_pr_auc"] > 2 * run.data.metrics["test_fraud_rate"]
    assert {"validation_pr_auc", "test_recall_at_1pct"} <= set(run.data.metrics)
    artifacts = {a.path for a in mlflow.MlflowClient().list_artifacts(run.info.run_id)}
    assert artifacts == {"model.txt", "metadata.json", "reference-scores.json"}


def test_a_training_set_built_with_other_features_is_refused():
    other = training_set().replace_schema_metadata({"features": "features-v0"})
    with pytest.raises(ValueError, match="features-v0"):
        train.fit(other)
