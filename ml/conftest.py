import pyarrow.parquet as pq
import pytest

from fraud import train
from made_training_set import training_set

# The risk service's own fixtures: its containers, settings and injected clock.
pytest_plugins = ["tests.conftest"]


@pytest.fixture(scope="session")
def store(tmp_path_factory) -> str:
    return f"sqlite:///{(tmp_path_factory.mktemp('store') / 'mlflow.db').as_posix()}"


@pytest.fixture(scope="session")
def run(tmp_path_factory, store):
    """One run of the training command, as tracked."""
    import mlflow  # only after fraud, which turns its telemetry off

    path = tmp_path_factory.mktemp("data") / "training-set.parquet"
    pq.write_table(training_set(), path)
    run_id = train.main(["--training-set", str(path), "--store", store])
    return mlflow.get_run(run_id)
