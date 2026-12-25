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


@dataclass(frozen=True)
class RuleSetResult:
    decision: str
    reason_codes: list[str]
    results: list[RuleResult]


def evaluate(rule_list: list[Rule], snapshot: dict) -> RuleSetResult:
    """Every rule of a rule set on the snapshot; the most restrictive action
    fired wins, and approve if none did. Rule sets live in risk.rule_sets."""
    results = [rule(snapshot) for rule in rule_list]
    fired = [r for r in results if r.status == FIRED]
    actions = {r.action for r in fired}
    decision = next((a for a in ACTIONS_BY_SEVERITY if a in actions), "approve")
    return RuleSetResult(decision, [r.reason_code for r in fired], results)
