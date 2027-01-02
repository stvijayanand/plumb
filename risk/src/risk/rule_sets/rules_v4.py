"""Rule set rules-v4: rules-v3 with AMOUNT_ANOMALY at 10 times the median instead of 5 (#175).
At 5 times, rules-v3 alone reviews about 5% of payments in the fraud model's validation
data, over the 2% target, and a score can only tighten a rule (ADR 0011).
Once released this file and its config must not change (see risk.rule_sets)."""

from statistics import median

from risk.rule_sets import rules_v3
from risk.rules import FIRED, NOT_EVALUATED, NOT_FIRED, RuleResult

VERSION = "rules-v4"

CONFIG = rules_v3.CONFIG | {
    "amount_anomaly_median_multiple": 10,
    # The lowest fraud score (fraud-v1) that proposes each action, chosen from the cost curve
    # (docs/cost-curve.md).
    "score_thresholds": {"step_up": 0.004, "review": 0.1, "decline": 0.97},
}


def amount_anomaly(snapshot: dict) -> RuleResult:
    """AMOUNT_ANOMALY: the payer has 3 or more payments that went through (the
    snapshot holds their last 50 amounts), and the amount is over 10 times their median."""
    amounts = snapshot["history"]["payer_amounts_cents"]
    if amounts is None or len(amounts) < CONFIG["amount_anomaly_min_payments"]:
        return RuleResult("amount_anomaly", NOT_EVALUATED)
    if snapshot["request"]["amount_cents"] > CONFIG["amount_anomaly_median_multiple"] * median(
        amounts
    ):
        return RuleResult("amount_anomaly", FIRED, action="review", reason_code="AMOUNT_ANOMALY")
    return RuleResult("amount_anomaly", NOT_FIRED)


RULES = [*(r for r in rules_v3.RULES if r is not rules_v3.amount_anomaly), amount_anomaly]
