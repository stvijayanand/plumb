"""Builds the training set: `uv run python -m fraud.training_set`.

One row per transaction: its id, time and split, the features (risk.features) of the snapshot
the service would have logged for it, and whether it was fraud."""

import argparse
import itertools
import json
from collections.abc import Iterable
from concurrent.futures import ProcessPoolExecutor
from datetime import UTC, datetime
from operator import attrgetter
from pathlib import Path

import pyarrow as pa
import pyarrow.compute as pc
import pyarrow.parquet as pq
from risk import features

from fraud import snapshots, sparkov
from fraud.sparkov import Transaction

DATA = Path(__file__).resolve().parents[2] / "data"

# Split by time, each period after the one before. At the dataset's start every payer looks
# new, so its first month only fills the histories. The test period is the publisher's own.
SPLITS = (
    ("warmup", datetime(2019, 1, 1, tzinfo=UTC)),
    ("train", datetime(2019, 2, 1, tzinfo=UTC)),
    ("validation", datetime(2020, 3, 1, tzinfo=UTC)),
    ("test", datetime(2020, 6, 21, 12, 14, tzinfo=UTC)),
)
_STARTS = [(name, int(start.timestamp() * 1000)) for name, start in SPLITS]


def split_of(at_ms: int) -> str:
    return next(name for name, start in reversed(_STARTS) if at_ms >= start)


def build(transactions: Iterable[Transaction], workers: int = 1) -> pa.Table:
    """Rows in time order. The transactions come grouped by payer, each payer's in time order;
    payers share no history, so they can be built apart."""
    payers = [list(g) for _, g in itertools.groupby(transactions, attrgetter("payer"))]
    if workers == 1:
        tables = list(map(_build_payer, payers))
    else:
        with ProcessPoolExecutor(workers) as pool:
            tables = list(pool.map(_build_payer, payers, chunksize=8))
    return pa.concat_tables(tables).sort_by([("at", "ascending"), ("transaction_id", "ascending")])


def _build_payer(transactions: list[Transaction]) -> pa.Table:
    columns: dict[str, list[float]] = {name: [] for name in features.NAMES}
    for snapshot in snapshots.of_payer(transactions):
        for name, value in features.features(snapshot).items():
            columns[name].append(value)
    return pa.table(
        {
            "transaction_id": [t.id for t in transactions],
            "at": pa.array([t.at_ms for t in transactions], pa.timestamp("ms", tz="UTC")),
            "split": [split_of(t.at_ms) for t in transactions],
            **{name: pa.array(values, pa.float64()) for name, values in columns.items()},
            "is_fraud": [t.is_fraud for t in transactions],
        }
    )


def summary(table: pa.Table) -> dict:
    rows = {}
    for name, _ in SPLITS:
        part = table.filter(pc.equal(table["split"], name))
        rows[name] = {"rows": part.num_rows, "fraud": pc.sum(part["is_fraud"]).as_py() or 0}
    return rows


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--raw", type=Path, default=DATA / "raw", help="the dataset's CSV files")
    parser.add_argument("--out", type=Path, default=DATA / "training-set.parquet")
    parser.add_argument("--workers", type=int, default=4)
    args = parser.parse_args()

    sparkov.fetch(args.raw)
    table = build(sparkov.read(args.raw), args.workers)
    metadata = {
        "features": features.VERSION,
        "dataset_sha256": json.dumps(sparkov.SHA256, sort_keys=True),
    }
    pq.write_table(table.replace_schema_metadata(metadata), args.out)
    for name, counts in summary(table).items():
        print(f"{name:<11}{counts['rows']:>10,} rows {counts['fraud']:>7,} fraud")


if __name__ == "__main__":
    main()
