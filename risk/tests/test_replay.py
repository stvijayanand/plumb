"""Replay, the rule set registry and the freeze check (#150)."""

import json
import os
import subprocess
import sys
import uuid
from pathlib import Path

from fastapi.testclient import TestClient

from risk import rule_sets, rules
from risk.app import create_app
from tests.conftest import Risk, attempt

CARD_GEO_MISMATCH = {"payer": {"country": "US"}, "payment_method": {"country": "BR"}}
RISK_DIR = Path(__file__).resolve().parents[1]


def _replay(client, attempt_id):
    return client.post(f"/v1/decisions/{attempt_id}/replay")


def test_replay_of_a_logged_decision_matches(risk):
    body = attempt(**CARD_GEO_MISMATCH)
    risk.decide(body)

    reply = _replay(risk.client, body["attempt_id"])

    assert reply.status_code == 200
    out = reply.json()
    assert out["match"] is True
    assert out["original"]["decision"] == out["replayed"]["decision"] == "step_up"
    assert out["original"]["reason_codes"] == out["replayed"]["reason_codes"] == ["GEO_MISMATCH"]
    assert out["original"]["rule_set"] == out["replayed"]["rule_set"] == "rules-v3"


def test_replay_of_an_unknown_attempt_is_404(risk):
    assert _replay(risk.client, str(uuid.uuid4())).status_code == 404
    assert _replay(risk.client, "not-a-uuid").status_code == 404


def test_replay_reports_a_mismatch_when_the_row_was_tampered_with(risk, admin):
    body = attempt(**CARD_GEO_MISMATCH)
    risk.decide(body)
    admin.execute(
        "UPDATE decision SET decision = 'approve' WHERE attempt_id = %s", (body["attempt_id"],)
    )

    out = _replay(risk.client, body["attempt_id"]).json()

    assert out["match"] is False
    assert out["original"]["decision"] == "approve"
    assert out["replayed"]["decision"] == "step_up"


def test_old_decisions_replay_under_their_version_after_the_live_one_moves(settings, monkeypatch):
    def always_decline(snapshot):
        return rules.RuleResult("always_decline", rules.FIRED, "decline", "TEST_DECLINE")

    monkeypatch.setitem(
        rule_sets.REGISTRY, "rules-v4", rule_sets.RuleSet("rules-v4", [always_decline], {})
    )
    old = attempt(**CARD_GEO_MISMATCH)
    new = attempt()
    with TestClient(create_app(settings)) as c:
        Risk(c).decide(old)
    from dataclasses import replace

    with TestClient(create_app(replace(settings, rule_set="rules-v4"))) as c:
        risk = Risk(c)
        decided = risk.decide(new).json()
        assert decided["rule_set"] == "rules-v4"
        assert decided["decision"] == "decline"

        replayed_old = _replay(c, old["attempt_id"]).json()
        assert replayed_old["match"] is True
        assert replayed_old["replayed"]["rule_set"] == "rules-v3"
        assert replayed_old["replayed"]["reason_codes"] == ["GEO_MISMATCH"]
        assert _replay(c, new["attempt_id"]).json()["match"] is True


def test_replay_of_a_rule_set_this_build_does_not_have_is_409(risk, admin):
    body = attempt()
    risk.decide(body)
    admin.execute(
        "UPDATE decision SET rule_set = 'rules-v0' WHERE attempt_id = %s", (body["attempt_id"],)
    )

    assert _replay(risk.client, body["attempt_id"]).status_code == 409


class TestFreeze:
    def test_every_released_version_matches_the_manifest(self):
        manifest = json.loads(rule_sets.MANIFEST.read_text())
        assert set(manifest) == set(rule_sets.RELEASED)
        for version in rule_sets.RELEASED:
            assert rule_sets.fingerprint(version) == manifest[version], (
                f"{version} is released and changed: make the change a new version"
            )

    def test_editing_the_rule_code_changes_the_fingerprint(self, tmp_path, monkeypatch):
        source = rule_sets.module_path("rules-v2").read_text()
        edited = tmp_path / "rules_v1.py"
        edited.write_text(source + "\n# edited\n")
        original = rule_sets.fingerprint("rules-v2")
        monkeypatch.setattr(rule_sets, "module_path", lambda v: edited)
        assert rule_sets.fingerprint("rules-v2") != original

    def test_editing_the_config_changes_the_fingerprint(self, monkeypatch):
        original = rule_sets.fingerprint("rules-v2")
        rs = rule_sets.REGISTRY["rules-v2"]
        monkeypatch.setitem(
            rule_sets.REGISTRY,
            "rules-v2",
            rule_sets.RuleSet(rs.version, rs.rules, {**rs.config, "changed": 1}),
        )
        assert rule_sets.fingerprint("rules-v2") != original


class TestBatchReplay:
    def _run(self, settings):
        return subprocess.run(
            [sys.executable, "-m", "risk.replay"],
            env={**os.environ, "RISK_DATABASE_URL": settings.database_url},
            cwd=RISK_DIR,
            capture_output=True,
            text=True,
            timeout=60,
        )

    def test_a_consistent_log_exits_zero_and_a_tampered_row_does_not(self, risk, settings, admin):
        # The database is shared by the session: start from an empty log.
        admin.execute("DELETE FROM shadow_decision")  # they refer to decisions
        admin.execute("DELETE FROM decision")
        ids = []
        for kwargs in ({}, CARD_GEO_MISMATCH):
            body = attempt(**kwargs)
            risk.decide(body)
            ids.append(body["attempt_id"])

        assert self._run(settings).returncode == 0

        admin.execute("UPDATE decision SET reason_codes = '{}' WHERE attempt_id = %s", (ids[1],))
        tampered = self._run(settings)

        assert tampered.returncode != 0
        assert ids[1] in tampered.stdout
        assert ids[0] not in tampered.stdout
