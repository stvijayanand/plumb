"""The Sparkov dataset (Kaggle kartik2112/fraud-detection, CC0): fetch it, check it is the
file this project was built on, and read it as Plumb payments.

How a transaction becomes a payment. The cardholder is the payer and their card the payment
method, both as digests. They all pay one merchant: Plumb keeps a payer's history within a
merchant, and spread over the dataset's ~700 merchants each history would be almost empty.
The merchant, category, coordinates and personal columns are not used.

Cards whose every transaction is fraud are left out. Genuine cardholders are all there from
the start, so a payer first seen later is always one of these, and a model would learn that a
new payer is a fraudster."""

import csv
import hashlib
import shutil
import urllib.request
import zipfile
from dataclasses import dataclass
from pathlib import Path

import duckdb

URL = "https://www.kaggle.com/api/v1/datasets/download/kartik2112/fraud-detection"
SHA256 = {
    "fraudTrain.csv": "fd7139200dbfcbed0b6742bbe05a4f1abce532c4fef20918228a651647a3e75d",
    "fraudTest.csv": "12d553ab19440c752d2531ee1af44bb64f12cc3d3839f1649f19e81c230545f0",
}
MERCHANT_ID = "sparkov"


@dataclass(frozen=True)
class Transaction:
    id: str
    payer: str
    at_ms: int  # the dataset's clock, read as UTC
    amount_cents: int
    is_fraud: bool


def fetch(directory: Path) -> None:
    """Downloads and extracts the dataset, unless the checked files are already there."""
    directory.mkdir(parents=True, exist_ok=True)
    if all((directory / name).exists() for name in SHA256):
        verify(directory)
        return
    archive = directory / "fraud-detection.zip"
    with urllib.request.urlopen(URL, timeout=60) as response, archive.open("wb") as out:
        shutil.copyfileobj(response, out)
    with zipfile.ZipFile(archive) as z:
        for name in SHA256:
            z.extract(name, directory)
    archive.unlink()
    verify(directory)


def verify(directory: Path) -> None:
    for name, expected in SHA256.items():
        with (directory / name).open("rb") as f:
            actual = hashlib.file_digest(f, "sha256").hexdigest()
        if actual != expected:
            raise ValueError(f"{name} is not the file this project was built on: {actual}")


def read(directory: Path) -> list[Transaction]:
    """Every transaction kept, grouped by payer, each payer's in time order."""
    files = [str(directory / name) for name in SHA256]
    rows = (
        duckdb.connect()
        .execute(
            """
            SELECT trans_num, left(sha256('sparkov:' || cc_num), 16),
                   epoch_ms(trans_date_trans_time), round(amt * 100)::BIGINT, is_fraud = 1
            FROM read_csv(?)
            QUALIFY NOT bool_and(is_fraud = 1) OVER (PARTITION BY cc_num)
            ORDER BY 2, 3, 1
            """,
            [files],
        )
        .fetchall()
    )
    return [Transaction(*row) for row in rows]


def sample() -> list[Transaction]:
    """130 transactions each of three payers, fraud included: small enough to commit, so the
    tests and a model's reference scores (fraud.train) need no dataset."""
    with Path(__file__).with_name("sparkov-sample.csv").open(newline="") as f:
        return [
            Transaction(
                r["id"], r["payer"], int(r["at_ms"]), int(r["amount_cents"]), r["is_fraud"] == "1"
            )
            for r in csv.DictReader(f)
        ]
