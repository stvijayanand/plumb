"""Rule set rules-v3: rules-v2 plus the two rules that read the payer's history (#153),
so all five launch rules run. Once released this file and its config must not change
(see risk.rule_sets)."""

from statistics import median

from risk.rule_sets import rules_v2
from risk.rules import FIRED, NOT_EVALUATED, NOT_FIRED, RuleResult

VERSION = "rules-v3"

CONFIG = rules_v2.CONFIG | {
    "new_payment_method_min_amount_cents": 100_000,  # $1,000
    "amount_anomaly_min_payments": 3,
    "amount_anomaly_median_multiple": 5,
}


def new_payment_method_large_amount(snapshot: dict) -> RuleResult:
    """NEW_PAYMENT_METHOD_LARGE_AMOUNT: the payer has never paid with this payment
    method, and the amount is $1,000 or more. Not evaluated without a payer reference
    or a payment-method fingerprint, which leave the history unknown."""
    paid_before = snapshot["history"]["payment_method_paid_before"]
    if paid_before is None:
        return RuleResult("new_payment_method_large_amount", NOT_EVALUATED)
    if not paid_before and (
        snapshot["request"]["amount_cents"] >= CONFIG["new_payment_method_min_amount_cents"]
    ):
        return RuleResult(
            "new_payment_method_large_amount",
            FIRED,
            action="step_up",
            reason_code="NEW_PAYMENT_METHOD_LARGE_AMOUNT",
        )
    return RuleResult("new_payment_method_large_amount", NOT_FIRED)


def amount_anomaly(snapshot: dict) -> RuleResult:
    """AMOUNT_ANOMALY: the payer has 3 or more payments that went through (the
    snapshot holds their last 50 amounts), and the amount is over 5 times their median."""
    amounts = snapshot["history"]["payer_amounts_cents"]
    if amounts is None or len(amounts) < CONFIG["amount_anomaly_min_payments"]:
        return RuleResult("amount_anomaly", NOT_EVALUATED)
    if snapshot["request"]["amount_cents"] > CONFIG["amount_anomaly_median_multiple"] * median(
        amounts
    ):
        return RuleResult("amount_anomaly", FIRED, action="review", reason_code="AMOUNT_ANOMALY")
    return RuleResult("amount_anomaly", NOT_FIRED)


RULES = [*rules_v2.RULES, new_payment_method_large_amount, amount_anomaly]
