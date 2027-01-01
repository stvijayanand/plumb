"""The feature snapshot the risk service would log for each of a payer's transactions, built
without Redis so that 1.8 million take seconds, not hours.

This repeats what risk.velocity and risk.history keep, so it could drift from them.
tests/test_skew.py holds it to the running service: same transactions, same snapshots."""

from collections import deque
from collections.abc import Iterable, Iterator
from datetime import UTC, datetime

from risk.history import SAMPLE_SIZE
from risk.velocity import ACTIVITY_CAP, ACTIVITY_WINDOWS, WINDOW_SECONDS

from fraud.sparkov import MERCHANT_ID, Transaction


def request(t: Transaction) -> dict:
    """The decision request the orchestrator would send for it."""
    attempt_id = f"{t.id[:8]}-{t.id[8:12]}-{t.id[12:16]}-{t.id[16:20]}-{t.id[20:32]}"
    return {
        "attempt_id": attempt_id,
        "payment_id": attempt_id,
        "merchant_id": MERCHANT_ID,
        "attempt_number": 1,
        "method": "card",
        "amount_cents": t.amount_cents,
        "psp_token": f"tok_{t.payer}",
        "payer": {"reference": t.payer},
        "payment_method": {"fingerprint": t.payer},
    }


def at(t: Transaction) -> datetime:
    return datetime.fromtimestamp(t.at_ms / 1000, UTC)


def of_payer(transactions: Iterable[Transaction]) -> Iterator[dict]:
    """One payer's snapshots, for their transactions in time order. A transaction is counted
    as an attempt before its own snapshot is taken, as the service does, and becomes a
    payment in the history only after."""
    attempts: deque[tuple[int, int]] = deque()  # (ms, cents), the last 7 days, oldest first
    paid: deque[int] = deque(maxlen=SAMPLE_SIZE)  # newest first
    longest = max(ACTIVITY_WINDOWS.values()) * 1000
    for t in transactions:
        previous = attempts[-1][0] if attempts else None
        attempts.append((t.at_ms, t.amount_cents))
        while attempts[0][0] < t.at_ms - longest or len(attempts) > ACTIVITY_CAP:
            attempts.popleft()
        if previous is not None and previous < t.at_ms - longest:
            previous = None  # the service has forgotten it too

        activity = {}
        for name, seconds in ACTIVITY_WINDOWS.items():
            amounts = [cents for ms, cents in attempts if ms >= t.at_ms - seconds * 1000]
            activity[f"attempts_{name}"] = len(amounts)
            activity[f"amount_cents_{name}"] = sum(amounts)
        activity["seconds_since_previous_attempt"] = (
            None if previous is None else (t.at_ms - previous) / 1000
        )
        recent = sum(ms >= t.at_ms - WINDOW_SECONDS * 1000 for ms, _ in attempts)
        yield {
            "request": request(t),
            "evaluated_at": at(t).isoformat(),
            "velocity": {
                "window_seconds": WINDOW_SECONDS,
                "method_attempts": recent,
                "payer_attempts": recent,
                "payer_distinct_methods": 1,
            },
            "activity": activity,
            "history": {
                "payment_method_paid_before": bool(paid),
                "payer_amounts_cents": list(paid),
            },
        }
        paid.appendleft(t.amount_cents)
