"""A made-up training set, small enough to train on in a second."""

import json

import numpy as np
import pyarrow as pa
from risk import features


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
