"""What decisions cost (design doc section 14), and the score thresholds that cost least.

The parameters are in one versioned file, cost-v1.json. A changed value is a new version."""

import json
from collections.abc import Sequence
from dataclasses import dataclass
from pathlib import Path

import numpy as np
from risk.rules import ACTIONS_BY_SEVERITY

PARAMETERS = Path(__file__).with_name("cost-v1.json")

# A decision's code is its severity, so the more restrictive of two is the larger.
ACTIONS = ACTIONS_BY_SEVERITY[::-1]  # approve, step_up, review, decline


@dataclass(frozen=True)
class Parameters:
    version: str
    chargeback_fee_cents: int
    lost_margin_rate: float
    review_cents: int
    step_up_genuine_loss_rate: float
    step_up_fraud_stop_rate: float
    review_rate_cap: float


def load(path: Path = PARAMETERS) -> Parameters:
    return Parameters(**json.loads(path.read_text()))


def codes(decisions: Sequence[str]) -> np.ndarray:
    return np.array([ACTIONS.index(d) for d in decisions], np.int8)


def costs(
    p: Parameters, decisions: np.ndarray, amount_cents: Sequence[int], is_fraud: Sequence[bool]
) -> np.ndarray:
    """Each payment's expected cost in cents. A review is taken to end in the right answer,
    so it costs the review and nothing else."""
    amount, fraud = np.asarray(amount_cents, float), np.asarray(is_fraud, bool)
    missed = amount + p.chargeback_fee_cents
    margin = p.lost_margin_rate * amount
    by_action = np.stack(
        [
            np.where(fraud, missed, 0),
            np.where(
                fraud,
                (1 - p.step_up_fraud_stop_rate) * missed,
                p.step_up_genuine_loss_rate * margin,
            ),
            np.full(len(amount), float(p.review_cents)),
            np.where(fraud, 0, margin),
        ]
    )
    return by_action[np.asarray(decisions), np.arange(len(amount))]


# The score's thresholds, as a rule set's config holds them (risk.challenger): action -> the
# lowest score that proposes it, mildest first.
THRESHOLD_ACTIONS = ACTIONS[1:]


class OverReviewCap(ValueError):
    pass


def decide(rules: np.ndarray, scores: Sequence[float], thresholds: dict[str, float]) -> np.ndarray:
    """What rules and score decide together: the more restrictive (ADR 0011). With no
    rules' decisions above approve, it is the model alone."""
    decisions = np.array(rules, np.int8)
    scores = np.asarray(scores, float)
    for action, threshold in thresholds.items():
        code = ACTIONS.index(action)
        decisions[(scores >= threshold) & (decisions < code)] = code
    return decisions


def choose(
    p: Parameters,
    rules: np.ndarray,
    scores: Sequence[float],
    amount_cents: Sequence[int],
    is_fraud: Sequence[bool],
    grid: Sequence[float],
) -> dict[str, float]:
    """The thresholds from `grid` (ascending), step_up <= review <= decline, that cost least
    while reviewing no more than the cap. An action whose threshold is never best is left
    out. Of equals, the highest, so the score stops no more than it has to."""
    rules = np.asarray(rules, np.int8)
    never = len(grid)  # the index that stands for "no threshold"
    # How many thresholds each score reaches: it is in grid[i]'s band if that is above i.
    reached = np.searchsorted(np.asarray(grid, float), np.asarray(scores, float), side="right")
    # below[b][i]: the cost (and reviews) of the payments under threshold i, if their score
    # band were b. Every band's total is then a difference of these.
    below_cost, below_reviews = [], []
    for band in range(len(ACTIONS)):
        decisions = np.maximum(rules, band)
        for totals, weights in (
            (below_cost, costs(p, decisions, amount_cents, is_fraud)),
            (below_reviews, decisions == ACTIONS.index("review")),
        ):
            by_reached = np.bincount(reached, weights, never + 1)
            totals.append(np.concatenate([[0], np.cumsum(by_reached)]))

    def total(below, step_up, review, decline):
        # "Never" takes in every payment: index never + 1.
        s, r, d = (np.where(t == never, never + 1, t + 1) for t in (step_up, review, decline))
        return (
            below[0][s]
            + (below[1][r] - below[1][s])
            + (below[2][d] - below[2][r])
            + (below[3][never + 1] - below[3][d])
        )

    index = np.arange(never + 1)
    review, decline = np.meshgrid(index, index, indexing="ij")
    cap = p.review_rate_cap * len(rules)
    best, chosen, fewest = np.inf, None, np.inf
    for step_up in index[::-1]:  # highest first, and only a cheaper one replaces it
        ordered = (review >= step_up) & (decline >= review)
        reviews = total(below_reviews, step_up, review, decline)
        fewest = min(fewest, reviews[ordered].min())
        within = np.where(
            ordered & (reviews <= cap), total(below_cost, step_up, review, decline), np.inf
        )
        flat = within[::-1, ::-1]  # argmin takes the first of equals: look from the highest
        i, j = np.unravel_index(np.argmin(flat), flat.shape)
        if flat[i, j] < best - 1e-6:
            best, chosen = flat[i, j], (step_up, never - i, never - j)
    if chosen is None:
        raise OverReviewCap(
            f"no thresholds review at most {p.review_rate_cap:.2%} of payments:"
            f" the least is {fewest / len(rules):.2%}"
        )
    return {
        action: float(grid[i])
        for action, i in zip(THRESHOLD_ACTIONS, chosen, strict=True)
        if i != never
    }


def report(
    p: Parameters, decisions: np.ndarray, amount_cents: Sequence[int], is_fraud: Sequence[bool]
) -> dict:
    """What a way of deciding catches and gets wrong, by count and amount. Caught fraud and
    false positives are expectations: a step-up stops only some fraud and loses only some
    genuine payers, and a review is taken to end in the right answer."""
    decisions = np.asarray(decisions)
    amount, fraud = np.asarray(amount_cents, np.int64), np.asarray(is_fraud, bool)

    def tally(mask, share=1.0) -> dict:
        share = np.broadcast_to(share, mask.shape)[mask]
        return {"count": float(share.sum()), "cents": float((share * amount[mask]).sum())}

    step_up = decisions == ACTIONS.index("step_up")
    decline = decisions == ACTIONS.index("decline")
    stopped = np.select(
        [step_up, decisions != ACTIONS.index("approve")], [p.step_up_fraud_stop_rate, 1.0]
    )
    lost = np.select([step_up, decline], [p.step_up_genuine_loss_rate, 1.0])
    return {
        "fraud": tally(fraud),
        "fraud_caught": tally(fraud, stopped),
        "false_positives": tally(~fraud, lost),
        "genuine_not_approved": tally(~fraud & (decisions != ACTIONS.index("approve"))),
        "decisions": {
            action: {
                "fraud": tally(fraud & (decisions == code)),
                "genuine": tally(~fraud & (decisions == code)),
            }
            for code, action in enumerate(ACTIONS)
        },
        "review_rate": float(np.mean(decisions == ACTIONS.index("review"))),
        "cost_cents": float(costs(p, decisions, amount, fraud).sum()),
    }
