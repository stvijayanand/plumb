"""The rule loop as a table: rules are pure functions of the snapshot, so this is
their interface. Fake rule sets are registered for the multi-rule cases."""

import pytest

from risk import rules
from risk.rules import FIRED, NOT_EVALUATED, NOT_FIRED, RuleResult


def fires(action: str, code: str):
    return lambda snapshot: RuleResult(code.lower(), FIRED, action=action, reason_code=code)


def quiet(snapshot):
    return RuleResult("quiet", NOT_FIRED)


def blind(snapshot):
    return RuleResult("blind", NOT_EVALUATED)


@pytest.mark.parametrize(
    ("rule_set", "decision", "codes"),
    [
        ([quiet, blind], "approve", []),
        ([fires("step_up", "A")], "step_up", ["A"]),
        ([fires("step_up", "A"), fires("review", "B")], "review", ["A", "B"]),
        ([fires("review", "B"), fires("step_up", "A")], "review", ["B", "A"]),
        (
            [fires("step_up", "A"), fires("decline", "C"), fires("review", "B")],
            "decline",
            ["A", "C", "B"],
        ),
        ([fires("review", "B"), quiet, blind], "review", ["B"]),
    ],
)
def test_the_most_restrictive_action_fired_wins_whatever_the_rule_order(
    monkeypatch, rule_set, decision, codes
):
    monkeypatch.setitem(rules.RULE_SETS, "test", rule_set)

    result = rules.evaluate("test", {"request": {}})

    assert result.decision == decision
    assert result.reason_codes == codes
    assert len(result.results) == len(rule_set)
