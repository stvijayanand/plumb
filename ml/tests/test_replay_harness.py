"""The replay harness (#177): a held-out period through the running service, relay and shadow
scorer gives, for every payment, what champion and challenger would decide on it."""

from datetime import UTC, datetime
from operator import attrgetter

import pytest
from risk import challenger, models, rule_sets

from fraud import replay_harness, snapshots
from fraud.sparkov import sample


def offline(transactions, start_ms) -> dict:
    """What each held-out payment should get, worked out without the service: from the
    snapshots the training set is built with."""
    model = models.load("fraud-v1")
    expected = {}
    for payer in {t.payer for t in transactions}:
        own = [t for t in transactions if t.payer == payer]
        for t, snapshot in zip(own, snapshots.of_payer(own), strict=True):
            if t.at_ms >= start_ms:
                tried = challenger.decide("rules-v4", model, snapshot)
                expected[t.id] = (
                    rule_sets.evaluate("rules-v3", snapshot).decision,
                    tried.decision,
                    pytest.approx(tried.score),
                )
    return expected


def test_the_held_out_period_is_decided_as_if_the_payers_had_always_been_there():
    transactions = sample()
    times = sorted(t.at_ms for t in transactions)
    start_ms = times[len(times) // 2]

    decided = replay_harness.run(transactions, start_ms)

    assert {d.transaction_id: (d.champion, d.challenger, d.score) for d in decided} == offline(
        transactions, start_ms
    )
    held_out = sorted((t for t in transactions if t.at_ms >= start_ms), key=attrgetter("id"))
    for d, t in zip(sorted(decided, key=attrgetter("transaction_id")), held_out, strict=True):
        assert d.decided_at == datetime.fromtimestamp(t.at_ms / 1000, UTC)  # the injected clock
        assert (d.amount_cents, d.is_fraud) == (t.amount_cents, t.is_fraud)
        assert d.scoring_ms > 0
