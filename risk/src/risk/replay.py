"""Replay: re-run a logged decision's rule set on its logged snapshot, and compare.
Batch: `python -m risk.replay` replays the whole decision log, lists every mismatch
and exits non-zero if there is any."""

import os
import sys

import psycopg
from psycopg.rows import dict_row

from risk import log, rule_sets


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
    """The attempt ids of every logged decision that does not replay to itself."""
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
    return bad


def main() -> int:
    bad = replay_log(os.environ["RISK_DATABASE_URL"])
    for attempt_id in bad:
        print(attempt_id)
    print(f"{len(bad)} mismatched decision(s)", file=sys.stderr)
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
