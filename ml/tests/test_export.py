"""Releasing a run's model to the risk service."""

import json

import pytest
from risk import models

from fraud import export
from test_train import run, store  # noqa: F401  the fixtures


@pytest.fixture
def risk(tmp_path):
    """A risk package with no models yet."""
    (tmp_path / "src/risk/models").mkdir(parents=True)
    (tmp_path / "src/risk/models/manifest.json").write_text("{}\n")
    (tmp_path / "tests").mkdir()
    return tmp_path


def test_an_exported_run_is_a_released_model_that_scores_as_trained(run, store, risk):  # noqa: F811
    export.main([run.info.run_id, "fraud-v9", "--store", store, "--risk", str(risk)])

    model = models.load("fraud-v9", risk / "src/risk/models")
    assert model.metadata["data_sha256"] == run.data.params["data_sha256"]
    references = json.loads((risk / "tests/fraud-v9-reference-scores.json").read_text())
    assert len(references) > 50
    for reference in references:
        assert model.score(reference["snapshot"]).score == pytest.approx(
            reference["score"], abs=1e-9
        )


def test_a_released_version_is_never_overwritten(run, store, risk):  # noqa: F811
    args = [run.info.run_id, "fraud-v9", "--store", store, "--risk", str(risk)]
    export.main(args)
    with pytest.raises(SystemExit, match="fraud-v9 is released"):
        export.main(args)
