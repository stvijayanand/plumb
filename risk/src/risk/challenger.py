"""What a challenger decides on a feature snapshot: a rule set's rules, and with a model, the
score's proposal too. The rules and the score propose independently and the most restrictive
wins (ADR 0011). A pure function, so a shadow decision replays like a live one."""

from dataclasses import asdict, dataclass

from risk import models, rule_sets
from risk.rules import ACTIONS_BY_SEVERITY

# A rule set's config may hold the score's thresholds: action -> the lowest score that
# proposes it. Without them the score is logged and proposes nothing.
SCORE_THRESHOLDS = "score_thresholds"
SCORE_REASON_CODES = {
    "decline": "MODEL_SCORE_DECLINE",
    "review": "MODEL_SCORE_REVIEW",
    "step_up": "MODEL_SCORE_STEP_UP",
}


def name(rule_set: str, model_version: str | None) -> str:
    """What a challenger is known by: one shadow decision per attempt for each name."""
    return f"{rule_set}+{model_version}" if model_version else rule_set


@dataclass(frozen=True)
class Outcome:
    decision: str
    reason_codes: list[str]
    rule_results: list[dict]
    score: float | None = None
    top_contributions: list[dict] | None = None


def decide(rule_set: str, model: models.Model | None, snapshot: dict) -> Outcome:
    rules = rule_sets.evaluate(rule_set, snapshot)
    results = [r.as_json() for r in rules.results]
    if model is None:
        return Outcome(rules.decision, rules.reason_codes, results)
    scored = model.score(snapshot)
    thresholds = rule_sets.get(rule_set).config.get(SCORE_THRESHOLDS, {})
    band = next(
        (a for a in ACTIONS_BY_SEVERITY if a in thresholds and scored.score >= thresholds[a]),
        None,
    )
    return Outcome(
        decision=min(rules.decision, band or "approve", key=ACTIONS_BY_SEVERITY.index),
        reason_codes=rules.reason_codes + ([SCORE_REASON_CODES[band]] if band else []),
        rule_results=results,
        score=scored.score,
        top_contributions=[asdict(c) for c in scored.top_contributions],
    )
