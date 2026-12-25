"""Rule set rules-v1. RELEASED: it has made decisions, so this file and its config
must not change (see risk.rule_sets and test_replay.TestFreeze). Change a rule or a
threshold by adding a new version beside this one."""

from risk.rules import FIRED, NOT_EVALUATED, NOT_FIRED, RuleResult

VERSION = "rules-v1"

CONFIG = {"geo_mismatch_action": "step_up"}


def geo_mismatch(snapshot: dict) -> RuleResult:
    """GEO_MISMATCH: a card whose issuing country differs from the payer's country."""
    request = snapshot["request"]
    payer_country = (request.get("payer") or {}).get("country")
    card_country = (request.get("payment_method") or {}).get("country")
    if request["method"] != "card" or payer_country is None or card_country is None:
        return RuleResult("geo_mismatch", NOT_EVALUATED)
    if card_country != payer_country:
        return RuleResult(
            "geo_mismatch", FIRED, action=CONFIG["geo_mismatch_action"], reason_code="GEO_MISMATCH"
        )
    return RuleResult("geo_mismatch", NOT_FIRED)


RULES = [geo_mismatch]
