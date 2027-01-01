"""Replay: re-run a logged decision's rule set on its logged snapshot, and compare.
A shadow decision is replayed the same way, with its challenger, on the live decision's
snapshot; its score need only match closely, as CPUs differ.

Batch: `python -m risk.replay` replays the whole decision log, shadow decisions included,
lists every mismatch and exits non-zero if there is any."""

import functools
import math
import os
import sys

import psycopg
from psycopg.rows import dict_row

from risk import challenger, log, models, rule_sets

# How far a replayed score may be from the logged one.
SCORE_TOLERANCE = 1e-9


def replay_entry(entry: dict) -> dict:
    """Raises rule_sets.UnknownRuleSet if this build lacks the logged version."""
    outcome = rule_sets.evaluate(entry["rule_set"], entry["snapshot"])
    original = {
        "rule_set": entry["rule_set"],
        "decision": entry["decision"],
        "reason_codes": list(entry["reason_codes"]),
    }
    replayed = {
        "rule_set": entry["rule_set"],
        "decision": outcome.decision,
        "reason_codes": outcome.reason_codes,
    }
    return {
        "attempt_id": entry["attempt_id"],
        "original": original,
        "replayed": replayed,
        "match": original == replayed,
    }


def replay_log(database_url: str) -> list[str]:
    """Every logged decision that does not replay to itself: a live one by its attempt id,
    a shadow one as `<attempt id> (<challenger>)`."""
    bad = []
    with psycopg.connect(database_url, row_factory=dict_row) as conn:
        with conn.cursor(name="replay") as cur:  # server-side: the log can be large
            cur.execute(f"SELECT {log.COLUMNS} FROM decision ORDER BY id")
            for row in cur:
                entry = log.entry_json(row)
                try:
                    if not replay_entry(entry)["match"]:
                        bad.append(entry["attempt_id"])
                except rule_sets.UnknownRuleSet:
                    bad.append(entry["attempt_id"])
        bad += _replay_shadows(conn)
    return bad


def _replay_shadows(conn: psycopg.Connection) -> list[str]:
    bad = []
    load = functools.cache(models.load)
    with conn.cursor(name="replay-shadow") as cur:
        cur.execute(
            "SELECT attempt_id, challenger, s.rule_set, model_version, s.decision,"
            " s.reason_codes, score, snapshot"
            " FROM shadow_decision s JOIN decision USING (attempt_id) ORDER BY s.id"
        )
        for row in cur:
            try:
                model = load(row["model_version"]) if row["model_version"] else None
                outcome = challenger.decide(row["rule_set"], model, row["snapshot"])
                match = (
                    outcome.decision == row["decision"]
                    and outcome.reason_codes == row["reason_codes"]
                    and (
                        model is None
                        or math.isclose(
                            outcome.score, row["score"], rel_tol=0, abs_tol=SCORE_TOLERANCE
                        )
                    )
                )
            except (rule_sets.UnknownRuleSet, models.UnknownModel, models.ChangedModel):
                match = False
            if not match:
                bad.append(f"{row['attempt_id']} ({row['challenger']})")
    return bad


def main() -> int:
    bad = replay_log(os.environ["RISK_DATABASE_URL"])
    for mismatch in bad:
        print(mismatch)
    print(f"{len(bad)} mismatched decision(s)", file=sys.stderr)
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
