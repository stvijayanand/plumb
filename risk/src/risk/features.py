"""The fraud model's features (#172): one definition, a pure function of the feature
snapshot, used to build the training set (ml/) and to score a live decision. Nothing else
computes a feature, so training and serving can't drift apart.

Left out on purpose, because the training data (Sparkov) can't teach them honestly:
- payment method, geography and distinct-method signals: each of its payers has one card;
- the time of day: its fraud is placed at night by the simulator, in the payer's local time,
  which Plumb doesn't know."""

from math import nan
from statistics import median

# A model names the feature set it was trained on. Changing a feature's meaning, adding or
# removing one is a new version, never an edit.
VERSION = "features-v1"

NAMES = (
    "amount",
    "attempts_10m",
    "attempts_1h",
    "attempts_24h",
    "attempts_7d",
    "amount_1h",
    "amount_24h",
    "amount_7d",
    "seconds_since_previous_attempt",
    "payments_known",
    "median_payment",
    "amount_to_median",
    "amount_to_largest",
)


def features(snapshot: dict) -> dict[str, float]:
    """Every feature by name, in NAMES order; amounts in USD. NaN is unknown: no payer
    reference, no history yet, or a snapshot logged before its inputs were recorded."""
    amount = snapshot["request"]["amount_cents"] / 100
    activity = snapshot.get("activity") or {}
    paid = snapshot["history"]["payer_amounts_cents"] if "history" in snapshot else None
    typical = median(paid) / 100 if paid else nan
    values = {
        "amount": amount,
        "attempts_10m": _number(snapshot["velocity"]["payer_attempts"]),
        "attempts_1h": _number(activity.get("attempts_1h")),
        "attempts_24h": _number(activity.get("attempts_24h")),
        "attempts_7d": _number(activity.get("attempts_7d")),
        "amount_1h": _number(activity.get("amount_cents_1h")) / 100,
        "amount_24h": _number(activity.get("amount_cents_24h")) / 100,
        "amount_7d": _number(activity.get("amount_cents_7d")) / 100,
        "seconds_since_previous_attempt": _number(activity.get("seconds_since_previous_attempt")),
        "payments_known": nan if paid is None else float(len(paid)),
        "median_payment": typical,
        "amount_to_median": amount / typical,
        "amount_to_largest": amount / (max(paid) / 100) if paid else nan,
    }
    return {name: values[name] for name in NAMES}


def _number(value: int | float | None) -> float:
    return nan if value is None else float(value)
