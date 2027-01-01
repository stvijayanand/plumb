"""No training/serving skew: for the same transactions, the snapshots built offline are the
ones the running risk service logs, and so are their features."""

import asyncio
import csv
import uuid
from operator import attrgetter
from pathlib import Path

import pytest
from redis.asyncio import Redis
from risk import features
from risk.history import History
from risk.velocity import ACTIVITY_CAP

from fraud import snapshots
from fraud.sparkov import Transaction

MINUTE, DAY = 60_000, 86_400_000
START = 1_577_836_800_000  # 2020-01-01


def sample() -> list[Transaction]:
    """130 transactions each of three Sparkov payers, fraud included."""
    with Path(__file__).with_name("sparkov-sample.csv").open(newline="") as f:
        return [
            Transaction(
                r["id"], r["payer"], int(r["at_ms"]), int(r["amount_cents"]), r["is_fraud"] == "1"
            )
            for r in csv.DictReader(f)
        ]


def edges() -> list[Transaction]:
    """What the sample rarely has: bursts, ties, each window's exact edge, long gaps, and
    more attempts than the activity cap."""
    times = [0, 0, 1, 10 * MINUTE, 10 * MINUTE + 1, 60 * MINUTE, 61 * MINUTE, DAY, DAY + 1]
    times += [7 * DAY, 7 * DAY + 1, 14 * DAY + 1, 21 * DAY + 2, 40 * DAY]
    times += [50 * DAY + i * MINUTE for i in range(ACTIVITY_CAP + 20)]
    return [
        Transaction(uuid.UUID(int=i + 1).hex, "payer-edge", START + ms, 100 + i, False)
        for i, ms in enumerate(times)
    ]


@pytest.mark.parametrize("transactions", [sample(), edges()], ids=["sparkov", "edges"])
def test_offline_snapshots_are_the_ones_the_service_logs(timed_risk, clock, settings, transactions):
    offline = {}
    for payer in {t.payer for t in transactions}:
        own = [t for t in transactions if t.payer == payer]
        for t, snapshot in zip(own, snapshots.of_payer(own), strict=True):
            offline[t.id] = snapshot

    with asyncio.Runner() as runner:
        redis = Redis.from_url(settings.redis_url)
        history = History(redis)
        for t in sorted(transactions, key=attrgetter("at_ms", "id")):
            clock.t = snapshots.at(t)
            body = snapshots.request(t)
            assert timed_risk.decide(body).status_code == 200
            logged = timed_risk.client.get(f"/v1/decisions/{body['attempt_id']}").json()
            assert offline[t.id] == logged["snapshot"]
            # repr, so that NaN equals NaN
            assert repr(features.features(offline[t.id])) == repr(
                features.features(logged["snapshot"])
            )
            # It goes through, and the features consumer learns it.
            runner.run(
                history.record(
                    payment_id=body["payment_id"],
                    merchant_id=body["merchant_id"],
                    payer_reference=t.payer,
                    fingerprint=t.payer,
                    amount_cents=t.amount_cents,
                )
            )
        runner.run(redis.aclose())
