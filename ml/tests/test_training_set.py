"""The training set: no row knows its own outcome or anything later, and the splits are in
time order."""

from dataclasses import replace
from datetime import UTC, datetime

import pytest
from risk import features

from fraud import sparkov, training_set
from fraud.sparkov import Transaction
from test_skew import sample


def feature_rows(transactions) -> dict[str, str]:
    table = training_set.build(transactions).select(["transaction_id", *features.NAMES])
    return {row.pop("transaction_id"): repr(row) for row in table.to_pylist()}


def test_no_features_see_a_later_transaction():
    transactions = sample()
    everything = feature_rows(transactions)
    cut = sorted(t.at_ms for t in transactions)[len(transactions) // 2]

    until_then = feature_rows([t for t in transactions if t.at_ms <= cut])

    assert 0 < len(until_then) < len(everything)
    assert until_then == {id: everything[id] for id in until_then}


def test_no_features_see_an_outcome():
    transactions = sample()
    flipped = [replace(t, is_fraud=not t.is_fraud) for t in transactions]

    assert feature_rows(flipped) == feature_rows(transactions)


def test_rows_carry_their_outcome_in_time_order():
    transactions = sample()
    table = training_set.build(transactions)

    assert dict(
        zip(*(table[c].to_pylist() for c in ("transaction_id", "is_fraud")), strict=True)
    ) == {t.id: t.is_fraud for t in transactions}
    assert sum(t.is_fraud for t in transactions) > 0
    times = table["at"].to_pylist()
    assert times == sorted(times)


def test_workers_change_nothing():
    # repr, so that NaN equals NaN
    one, two = (training_set.build(sample(), workers=n).to_pylist() for n in (1, 2))
    assert repr(two) == repr(one)


@pytest.mark.parametrize(
    ("at", "split"),
    [
        (datetime(2019, 1, 1, tzinfo=UTC), "warmup"),
        (datetime(2019, 2, 1, tzinfo=UTC), "train"),
        (datetime(2020, 2, 29, 23, 59, 59, tzinfo=UTC), "train"),
        (datetime(2020, 3, 1, tzinfo=UTC), "validation"),
        (datetime(2020, 6, 21, 12, 13, 37, tzinfo=UTC), "validation"),
        (datetime(2020, 6, 21, 12, 14, 25, tzinfo=UTC), "test"),
        (datetime(2020, 12, 31, 23, 59, 34, tzinfo=UTC), "test"),
    ],
)
def test_the_split_is_by_time(at, split):
    assert training_set.split_of(int(at.timestamp() * 1000)) == split


def test_reading_the_dataset(tmp_path):
    header = "trans_num,cc_num,trans_date_trans_time,amt,is_fraud\n"
    (tmp_path / "fraudTrain.csv").write_text(
        header + "b,1,2019-01-01 00:00:18,4.97,0\na,1,2019-01-01 00:00:17,1.10,1\n"
        "c,2,2019-01-02 00:00:00,9.99,1\n"  # a card with nothing but fraud
    )
    (tmp_path / "fraudTest.csv").write_text(header + "d,1,2020-07-01 00:00:00,28948.90,0\n")

    rows = sparkov.read(tmp_path)

    payer = rows[0].payer
    assert payer != "1"
    assert rows == [
        Transaction("a", payer, 1_546_300_817_000, 110, True),
        Transaction("b", payer, 1_546_300_818_000, 497, False),
        Transaction("d", payer, 1_593_561_600_000, 2_894_890, False),
    ]


def test_a_changed_file_is_refused(tmp_path):
    for name in sparkov.SHA256:
        (tmp_path / name).write_text("not the dataset")
    with pytest.raises(ValueError, match="not the file"):
        sparkov.fetch(tmp_path)
