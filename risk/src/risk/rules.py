"""Rule sets. A rule is a pure function of the feature snapshot: it never reads
Redis, the database or the clock, so a logged decision can be replayed from its
logged snapshot alone."""

from collections.abc import Callable
from dataclasses import asdict, dataclass

# Most restrictive first: decline > review > step up > approve.
ACTIONS_BY_SEVERITY = ("decline", "review", "step_up", "approve")

FIRED = "fired"
NOT_FIRED = "not_fired"
NOT_EVALUATED = "not_evaluated"


@dataclass(frozen=True)
class RuleResult:
    rule: str
    status: str
    action: str | None = None
    reason_code: str | None = None

    def as_json(self) -> dict:
        return {k: v for k, v in asdict(self).items() if v is not None}


Rule = Callable[[dict], RuleResult]


def geo_mismatch(snapshot: dict) -> RuleResult:
    """GEO_MISMATCH: a card whose issuing country differs from the payer's country."""
    request = snapshot["request"]
    payer_country = (request.get("payer") or {}).get("country")
    card_country = (request.get("payment_method") or {}).get("country")
    if request["method"] != "card" or payer_country is None or card_country is None:
        return RuleResult("geo_mismatch", NOT_EVALUATED)
    if card_country != payer_country:
        return RuleResult("geo_mismatch", FIRED, action="step_up", reason_code="GEO_MISMATCH")
    return RuleResult("geo_mismatch", NOT_FIRED)


VELOCITY_EXTREME_PAYER_ATTEMPTS = 10
VELOCITY_EXTREME_PAYER_METHODS = 5
VELOCITY_EXTREME_METHOD_ATTEMPTS = 10
VELOCITY_ELEVATED_ATTEMPTS = 4


def _velocity(snapshot: dict) -> dict:
    return snapshot["velocity"]


def velocity_extreme(snapshot: dict) -> RuleResult:
    """VELOCITY_EXTREME (card testing): 10 attempts by the payer, 5 distinct payment
    methods by the payer, or 10 attempts with the payment method in the window."""
    v = _velocity(snapshot)
    payer_attempts, payer_methods = v["payer_attempts"], v["payer_distinct_methods"]
    hit = (
        v["method_attempts"] >= VELOCITY_EXTREME_METHOD_ATTEMPTS
        or (payer_attempts is not None and payer_attempts >= VELOCITY_EXTREME_PAYER_ATTEMPTS)
        or (payer_methods is not None and payer_methods >= VELOCITY_EXTREME_PAYER_METHODS)
    )
    if hit:
        return RuleResult(
            "velocity_extreme", FIRED, action="decline", reason_code="VELOCITY_EXTREME"
        )
    return RuleResult("velocity_extreme", NOT_FIRED)


def velocity_elevated(snapshot: dict) -> RuleResult:
    """VELOCITY_ELEVATED: 4 attempts by the payer or with the payment method in the window."""
    v = _velocity(snapshot)
    payer_attempts = v["payer_attempts"]
    hit = v["method_attempts"] >= VELOCITY_ELEVATED_ATTEMPTS or (
        payer_attempts is not None and payer_attempts >= VELOCITY_ELEVATED_ATTEMPTS
    )
    if hit:
        return RuleResult(
            "velocity_elevated", FIRED, action="step_up", reason_code="VELOCITY_ELEVATED"
        )
    return RuleResult("velocity_elevated", NOT_FIRED)


RULE_SETS: dict[str, list[Rule]] = {
    "rules-v1": [geo_mismatch, velocity_extreme, velocity_elevated],
}


@dataclass(frozen=True)
class RuleSetResult:
    decision: str
    reason_codes: list[str]
    results: list[RuleResult]


def evaluate(rule_set: str, snapshot: dict) -> RuleSetResult:
    """Every rule of the rule set on the snapshot; the most restrictive action
    fired wins, and approve if none did."""
    results = [rule(snapshot) for rule in RULE_SETS[rule_set]]
    fired = [r for r in results if r.status == FIRED]
    actions = {r.action for r in fired}
    decision = next((a for a in ACTIONS_BY_SEVERITY if a in actions), "approve")
    return RuleSetResult(decision, [r.reason_code for r in fired], results)
