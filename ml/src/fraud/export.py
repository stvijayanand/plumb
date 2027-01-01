"""Releases a training run's model to the risk service: `uv run python -m fraud.export RUN
fraud-v1`, RUN being the id fraud.train printed.

It copies the run's model and metadata into risk.models and adds their fingerprint to its
manifest, and the run's reference scores into the risk service's tests. A released version
never changes, so a better model is the next version."""

import argparse
import json
from pathlib import Path

import mlflow
from risk import models

from fraud.train import STORE

RISK = Path(__file__).resolve().parents[3] / "risk"


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("run")
    parser.add_argument("version", help="fraud-v<n>")
    parser.add_argument("--store", default=STORE)
    parser.add_argument("--risk", type=Path, default=RISK, help="the risk service's directory")
    args = parser.parse_args(argv)

    directory = args.risk / "src/risk/models"
    manifest_file = directory / models.MANIFEST.name
    manifest = json.loads(manifest_file.read_text())
    if args.version in manifest:
        raise SystemExit(f"{args.version} is released: export this run as the next version")

    mlflow.set_tracking_uri(args.store)
    for artifact, to in {
        "model.txt": directory / f"{args.version}.txt",
        "metadata.json": directory / f"{args.version}.json",
        "reference-scores.json": args.risk / "tests" / f"{args.version}-reference-scores.json",
    }.items():
        text = mlflow.artifacts.load_text(f"runs:/{args.run}/{artifact}")
        to.write_text(text, encoding="utf-8", newline="\n")
    manifest[args.version] = models.fingerprint(args.version, directory)
    manifest_file.write_text(json.dumps(manifest, indent=2) + "\n", newline="\n")
    print(f"released {args.version}: {manifest[args.version]}")


if __name__ == "__main__":
    main()
