"""Rule set rules-v2: rules-v1's geography rule plus the two velocity rules (#149).
Once released this file and its config must not change (see risk.rule_sets)."""

from risk.rule_sets import rules_v1
from risk.rules import FIRED, NOT_FIRED, RuleResult

VERSION = "rules-v2"

CONFIG = {
    "geo_mismatch_action": "step_up",
    "velocity_extreme_payer_attempts": 10,
    "velocity_extreme_payer_methods": 5,
    "velocity_extreme_method_attempts": 10,
    "velocity_elevated_attempts": 4,
}


def velocity_extreme(snapshot: dict) -> RuleResult:
    """VELOCITY_EXTREME (card testing): 10 attempts by the payer, 5 distinct payment
    methods by the payer, or 10 attempts with the payment method in the window."""
    v = snapshot["velocity"]
    payer_attempts, payer_methods = v["payer_attempts"], v["payer_distinct_methods"]
    hit = (
        v["method_attempts"] >= CONFIG["velocity_extreme_method_attempts"]
        or (
            payer_attempts is not None
            and payer_attempts >= CONFIG["velocity_extreme_payer_attempts"]
        )
        or (
            payer_methods is not None
            and payer_methods >= CONFIG["velocity_extreme_payer_methods"]
        )
    )
    if hit:
        return RuleResult(
            "velocity_extreme", FIRED, action="decline", reason_code="VELOCITY_EXTREME"
        )
    return RuleResult("velocity_extreme", NOT_FIRED)


def velocity_elevated(snapshot: dict) -> RuleResult:
    """VELOCITY_ELEVATED: 4 attempts by the payer or with the payment method in the window."""
    v = snapshot["velocity"]
    limit = CONFIG["velocity_elevated_attempts"]
    payer_attempts = v["payer_attempts"]
    if v["method_attempts"] >= limit or (payer_attempts is not None and payer_attempts >= limit):
        return RuleResult(
            "velocity_elevated", FIRED, action="step_up", reason_code="VELOCITY_ELEVATED"
        )
    return RuleResult("velocity_elevated", NOT_FIRED)


RULES = [rules_v1.geo_mismatch, velocity_extreme, velocity_elevated]
