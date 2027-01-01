"""Training: the same data and seed give the same model, and every run is tracked."""

from pathlib import Path

import lightgbm as lgb
import mlflow
import pytest

from fraud import train
from made_training_set import training_set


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


def test_the_tracked_model_loads_and_is_the_one_trained(run):
    # Bytes, as LightGBM can't read a model whose line endings changed.
    path = mlflow.artifacts.download_artifacts(f"runs:/{run.info.run_id}/model.txt")
    assert Path(path).read_bytes() == train.fit(training_set()).text.encode()
    assert lgb.Booster(model_file=path).num_trees() == int(run.data.params["trees"])


def test_a_training_set_built_with_other_features_is_refused():
    other = training_set().replace_schema_metadata({"features": "features-v0"})
    with pytest.raises(ValueError, match="features-v0"):
        train.fit(other)
