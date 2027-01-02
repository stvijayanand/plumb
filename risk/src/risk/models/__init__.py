"""The released fraud models, and scoring with them (#173). Scoring is a pure function of the
feature snapshot, like a rule set's rules, so a logged score can be replayed.

A released version is two files here, exported from a training run by ml/ (fraud.export) and
never edited: `<version>.txt`, the model in LightGBM's text format, and `<version>.json`, what
it was trained on and how well it did. `manifest.json` holds each version's fingerprint. A test
compares them, so changing a released model fails CI, and a changed one doesn't load."""

import hashlib
import json
from dataclasses import dataclass
from pathlib import Path

import lightgbm as lgb
import numpy as np

from risk import features

DIRECTORY = Path(__file__).parent
MANIFEST = DIRECTORY / "manifest.json"
TOP_CONTRIBUTIONS = 3


class UnknownModel(KeyError):
    pass


class ChangedModel(ValueError):
    """The files are not the ones released."""


@dataclass(frozen=True)
class Contribution:
    """How far one feature moved the score, in log-odds: above 0 towards fraud."""

    feature: str
    log_odds: float


@dataclass(frozen=True)
class Score:
    model: str
    score: float  # the probability of fraud, as the training data has it
    top_contributions: tuple[Contribution, ...]  # furthest from 0 first


class Model:
    def __init__(self, version: str, text: str, metadata: dict):
        if metadata["features"] != features.VERSION:
            raise ValueError(f"{version} needs {metadata['features']}, not {features.VERSION}")
        self.version = version
        self.metadata = metadata
        self._booster = lgb.Booster(model_str=text)

    def predict(self, rows: np.ndarray) -> np.ndarray:
        """The score alone, of each row of features in features.NAMES order."""
        # One thread: live scoring is one row, where starting more costs more than it saves.
        return self._booster.predict(rows, num_threads=1)

    def score(self, snapshot: dict) -> Score:
        row = np.array([list(features.features(snapshot).values())])
        score = self.predict(row)[0]
        # The last one is the base every payment starts from, not a feature.
        shares = self._booster.predict(row, pred_contrib=True, num_threads=1)[0][:-1]
        largest = np.argsort(-np.abs(shares), kind="stable")[:TOP_CONTRIBUTIONS]
        return Score(
            self.version,
            float(score),
            tuple(Contribution(features.NAMES[i], float(shares[i])) for i in largest),
        )


def load(version: str, directory: Path = DIRECTORY) -> Model:
    """Reads and parses the files each time: load once, then score many."""
    released = json.loads((directory / MANIFEST.name).read_text())
    if version not in released:
        raise UnknownModel(version)
    if fingerprint(version, directory) != released[version]:
        raise ChangedModel(f"{version} is not the model that was released")
    text, metadata = _files(version, directory)
    return Model(version, text.decode(), json.loads(metadata))


def fingerprint(version: str, directory: Path = DIRECTORY) -> str:
    """SHA-256 of the version's model and metadata."""
    return hashlib.sha256(b"\0".join(_files(version, directory))).hexdigest()


def _files(version: str, directory: Path) -> tuple[bytes, bytes]:
    # Line endings normalised, as a Windows checkout may change them. LightGBM's text also
    # holds byte offsets into itself, which only hold with the endings it was written with.
    model, metadata = (
        (directory / f"{version}{suffix}").read_bytes().replace(b"\r\n", b"\n")
        for suffix in (".txt", ".json")
    )
    return model, metadata
