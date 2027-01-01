"""Released fraud models: frozen, and scoring as they did when they were trained. CI runs this
file on x86 and ARM."""

import json
from pathlib import Path

import pytest

from risk import models

RELEASED = sorted(json.loads(models.MANIFEST.read_text()))
# Training and serving may run on different CPUs, so scores match closely, not exactly.
TOLERANCE = 1e-9


def reference_scores(version: str) -> list[dict]:
    """Snapshots, each with the score and contributions the model gave it in training."""
    name = f"{version}-reference-scores.json"
    return json.loads(Path(__file__).with_name(name).read_text())


@pytest.mark.parametrize("version", RELEASED)
class TestScoring:
    def test_scores_match_training(self, version):
        model = models.load(version)
        references = reference_scores(version)
        assert (
            min(r["score"] for r in references) < 0.01 < 0.9 < max(r["score"] for r in references)
        ), "the references must cover both ends of the score"
        for reference in references:
            scored = model.score(reference["snapshot"])
            assert scored.score == pytest.approx(reference["score"], abs=TOLERANCE)
            assert scored.model == version

    def test_the_top_three_contributions_are_trainings_largest(self, version):
        model = models.load(version)
        for reference in reference_scores(version):
            largest = sorted(reference["contributions"].items(), key=lambda c: -abs(c[1]))[:3]
            top = model.score(reference["snapshot"]).top_contributions
            assert [c.feature for c in top] == [name for name, _ in largest]
            assert [c.log_odds for c in top] == pytest.approx(
                [value for _, value in largest], abs=TOLERANCE
            )

    def test_a_snapshot_with_unknown_features_still_scores(self, version):
        """No payer reference, and logged before payer activity was recorded."""
        snapshot = {
            "request": {"amount_cents": 12_000},
            "velocity": {"payer_attempts": None},
            "history": {"payer_amounts_cents": None},
        }
        scored = models.load(version).score(snapshot)
        assert 0 < scored.score < 1
        assert len(scored.top_contributions) == 3


class TestFreeze:
    def test_every_released_model_matches_the_manifest(self):
        manifest = json.loads(models.MANIFEST.read_text())
        artifacts = {p.stem for p in models.DIRECTORY.glob("fraud-*.*")}
        assert set(manifest) == artifacts
        for version in manifest:
            assert models.fingerprint(version) == manifest[version], (
                f"{version} is released and changed: make the change a new version"
            )

    @pytest.mark.parametrize("suffix", [".txt", ".json"])
    def test_a_changed_artifact_or_metadata_does_not_load(self, tmp_path, suffix):
        version = RELEASED[0]
        for path in models.DIRECTORY.iterdir():
            if path.is_file():
                (tmp_path / path.name).write_bytes(path.read_bytes())
        models.load(version, tmp_path)  # a true copy does
        with (tmp_path / f"{version}{suffix}").open("a") as f:
            f.write("\n")
        with pytest.raises(models.ChangedModel, match=version):
            models.load(version, tmp_path)

    def test_an_unknown_model(self):
        with pytest.raises(models.UnknownModel):
            models.load("fraud-v0")
