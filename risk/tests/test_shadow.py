"""The shadow scorer (#174) against Testcontainers Postgres, Redis and Kafka: decisions made
through the API are relayed to `risk.decisions`, and the scorer logs the challenger's shadow
decision for each, which nothing live ever sees."""

import asyncio
import json
import threading
import time
import uuid
from contextlib import closing
from dataclasses import replace

import jsonschema
import psycopg
import pytest
from confluent_kafka import Consumer, KafkaException, Producer, TopicPartition
from confluent_kafka.admin import AdminClient, NewTopic

from risk import models, replay, rule_sets, shadow
from risk.config import RelaySettings, ShadowSettings
from risk.relay import Relay
from risk.rules import FIRED, RuleResult
from tests.conftest import REPO, _dsn, attempt
from tests.test_metrics_api import scrape

TOPIC = "risk.decisions"
EVENT_SCHEMA = jsonschema.Draft202012Validator(
    json.loads((REPO / "schemas" / "events" / "risk.decision.v1.schema.json").read_text()),
    format_checker=jsonschema.FormatChecker(),
)
PARKED = ("risk_shadow_parked_events", ())


def _declines_everything(snapshot: dict) -> RuleResult:
    return RuleResult("strict", FIRED, action="decline", reason_code="STRICT")


def _crashes(snapshot: dict) -> RuleResult:
    raise RuntimeError("this challenger is broken")


@pytest.fixture
def challenger_rules(monkeypatch):
    """Registers a rule set that exists only for one test, to be the challenger."""

    def register(version: str, rules: list, config: dict | None = None) -> str:
        monkeypatch.setitem(
            rule_sets.REGISTRY, version, rule_sets.RuleSet(version, rules, config or {})
        )
        return version

    return register


@pytest.fixture
def superuser(postgres, migrated):
    """The database's superuser, which can empty the tables the tests count. It empties the
    shadow log afterwards too: a rule set that existed for one test would not replay."""
    dsn = _dsn(postgres, "postgres")
    with psycopg.connect(dsn, autocommit=True, options="-c search_path=risk") as conn:
        conn.execute("DELETE FROM shadow_decision")
        conn.execute("DELETE FROM shadow_dead_letter")
        conn.execute("DELETE FROM outbox")
        yield conn
        conn.execute("DELETE FROM shadow_decision")
        conn.execute("DELETE FROM shadow_dead_letter")


@pytest.fixture
def relay(migrated, kafka, superuser):
    settings = RelaySettings(
        database_url=_dsn(migrated, "risk_relay"),
        kafka_bootstrap_servers=kafka.get_bootstrap_server(),
    )
    with closing(Relay(settings)) as r:
        yield r


def _watermarks(consumer: Consumer, partition: int) -> tuple[int, int] | None:
    try:
        return consumer.get_watermark_offsets(TopicPartition(TOPIC, partition), timeout=10)
    except KafkaException:
        return None


@pytest.fixture
def scoring(settings, kafka, superuser) -> ShadowSettings:
    """A scorer's settings, in a group of its own that starts at the topic's present end, so it
    reads only what this test publishes."""
    servers = kafka.get_bootstrap_server()
    admin = AdminClient({"bootstrap.servers": servers})
    if TOPIC not in admin.list_topics(timeout=10).topics:
        admin.create_topics([NewTopic(TOPIC, 6, 1)])[TOPIC].result(30)
    group = f"risk-shadow-{uuid.uuid4().hex[:8]}"
    consumer = Consumer({"bootstrap.servers": servers, "group.id": group})
    try:
        ends = []
        for p in consumer.list_topics(TOPIC, timeout=10).topics[TOPIC].partitions:
            # a topic just created may not have its leaders yet
            _, high = eventually(lambda p=p: _watermarks(consumer, p), timeout=30)
            ends.append(TopicPartition(TOPIC, p, high))
        consumer.commit(offsets=ends, asynchronous=False)
    finally:
        consumer.close()
    return ShadowSettings(
        database_url=settings.database_url,
        kafka_bootstrap_servers=servers,
        rule_set="rules-v3",
        consumer_group=group,
    )


@pytest.fixture
def run_scorer():
    started = []

    def start(settings: ShadowSettings):
        stop = threading.Event()
        scorer = shadow.ShadowScorer(settings, backoff_seconds=0.05)
        thread = threading.Thread(target=scorer.run, args=(stop,), daemon=True)
        thread.start()

        def end():
            stop.set()
            thread.join(30)

        started.append(end)
        return end

    yield start
    for end in started:
        end()


def eventually(check, *, timeout=60.0):
    deadline = time.monotonic() + timeout
    while True:
        value = check()
        if value:
            return value
        if time.monotonic() > deadline:
            raise AssertionError("timed out waiting for the scorer")
        time.sleep(0.2)


def decide(risk, **overrides) -> dict:
    body = attempt(**overrides)
    assert risk.decide(body).status_code == 200
    return body


def shadows(conn, attempt_id: str | None = None) -> list[dict]:
    cursor = conn.cursor(row_factory=psycopg.rows.dict_row)
    return cursor.execute(
        "SELECT attempt_id::text, challenger, rule_set, model_version, decision, reason_codes,"
        " score, top_contributions FROM shadow_decision"
        " WHERE attempt_id::text = COALESCE(%s, attempt_id::text) ORDER BY id",
        (attempt_id,),
    ).fetchall()


def shadow_events(conn) -> list[dict]:
    rows = conn.execute(
        "SELECT payload FROM outbox WHERE payload->>'role' = 'shadow' ORDER BY id"
    ).fetchall()
    return [payload for (payload,) in rows]


def parked(conn) -> int:
    query = "SELECT count(*) FROM shadow_dead_letter WHERE redriven_at IS NULL"
    return conn.execute(query).fetchone()[0]


def caught_up(settings: ShadowSettings) -> bool:
    """Whether the scorer's group has committed everything on the topic."""
    consumer = Consumer(
        {"bootstrap.servers": settings.kafka_bootstrap_servers, "group.id": settings.consumer_group}
    )
    try:
        partitions = consumer.list_topics(TOPIC, timeout=10).topics[TOPIC].partitions
        asked = [TopicPartition(TOPIC, p) for p in partitions]
        return all(
            consumer.get_watermark_offsets(c, timeout=10)[1]
            == max(c.offset, consumer.get_watermark_offsets(c, timeout=10)[0])
            for c in consumer.committed(asked, timeout=10)
        )
    finally:
        consumer.close()


def test_each_live_decision_gets_one_shadow_decision_on_its_own_snapshot(
    risk, relay, scoring, run_scorer, superuser, challenger_rules
):
    live = [decide(risk), decide(risk, method="ach")]
    relay.publish_all()
    run_scorer(replace(scoring, rule_set=challenger_rules("rules-strict", [_declines_everything])))

    eventually(lambda: len(shadows(superuser)) == 2)
    for body in live:
        [row] = shadows(superuser, body["attempt_id"])
        assert row["challenger"] == row["rule_set"] == "rules-strict"
        assert row["model_version"] is None and row["score"] is None
        assert (row["decision"], row["reason_codes"]) == ("decline", ["STRICT"])
    events = shadow_events(superuser)
    assert sorted(e["attempt_id"] for e in events) == sorted(b["attempt_id"] for b in live)
    for event in events:
        EVENT_SCHEMA.validate(event)
        assert event["rule_set"] == "rules-strict"
        assert event["decision"] == "decline"
        assert "score" not in event and "model_version" not in event


def test_a_duplicate_event_adds_none_and_shadow_events_are_not_scored(
    risk, relay, scoring, run_scorer, superuser
):
    body = decide(risk)
    relay.publish_all()
    run_scorer(scoring)
    eventually(lambda: shadows(superuser))

    superuser.execute("UPDATE outbox SET published_at = NULL")  # both are sent again
    assert relay.publish_all() == 2  # the live event and the shadow event
    eventually(lambda: caught_up(scoring))

    assert [r["attempt_id"] for r in shadows(superuser)] == [body["attempt_id"]]
    assert len(shadow_events(superuser)) == 1
    assert parked(superuser) == 0


def test_a_shadow_decision_never_shows_in_the_api_or_the_live_metrics(
    risk, relay, scoring, run_scorer, superuser, challenger_rules
):
    body = decide(risk)
    url = f"/v1/decisions/{body['attempt_id']}"
    entry = risk.client.get(url).json()
    before = scrape(risk)
    relay.publish_all()
    run_scorer(replace(scoring, rule_set=challenger_rules("rules-strict", [_declines_everything])))
    eventually(lambda: shadows(superuser))

    assert risk.client.get(url).json() == entry
    assert risk.decide(body).json()["decision"] == "approve"
    after = scrape(risk)
    for name, labels in set(before) | set(after):
        if name.startswith(("risk_decisions", "risk_rules_fired")):
            assert after.get((name, labels)) == before.get((name, labels)), name


def test_a_challenger_that_fails_parks_its_events_and_redrive_scores_them(
    risk, relay, scoring, run_scorer, superuser, challenger_rules
):
    broken = replace(scoring, rule_set=challenger_rules("rules-next", [_crashes]))
    first = decide(risk)
    relay.publish_all()
    stop = run_scorer(broken)
    eventually(lambda: parked(superuser) == 1)
    assert shadows(superuser) == []
    assert scrape(risk)[PARKED] == 1
    second = decide(risk)  # the live service carries on
    assert risk.client.get(f"/v1/decisions/{second['attempt_id']}").json()["decision"] == "approve"
    relay.publish_all()
    eventually(lambda: parked(superuser) == 2)  # the scorer carries on too
    stop()

    assert asyncio.run(shadow.redrive(broken)) == (0, 2)  # the cause is still there
    challenger_rules("rules-next", [_declines_everything])  # fixed
    assert asyncio.run(shadow.redrive(broken)) == (2, 0)
    assert asyncio.run(shadow.redrive(broken)) == (0, 0)
    assert sorted(r["attempt_id"] for r in shadows(superuser)) == sorted(
        [first["attempt_id"], second["attempt_id"]]
    )
    assert scrape(risk)[PARKED] == 0


def test_a_slow_challenger_leaves_live_decisions_and_their_latency_alone(
    risk, relay, scoring, run_scorer, superuser, challenger_rules
):
    scoring_now, release = threading.Event(), threading.Event()

    def stuck(snapshot: dict) -> RuleResult:
        scoring_now.set()
        release.wait(30)
        return _declines_everything(snapshot)

    decide(risk)
    relay.publish_all()
    run_scorer(replace(scoring, rule_set=challenger_rules("rules-slow", [stuck])))
    assert scoring_now.wait(60)
    try:
        started = time.perf_counter()
        body = decide(risk)
        elapsed = time.perf_counter() - started
        assert elapsed < 5, "the live decision waited for the challenger"
        entry = risk.client.get(f"/v1/decisions/{body['attempt_id']}").json()
        assert entry["decision"] == "approve"
        assert shadows(superuser) == []  # the challenger is still at the first
    finally:
        release.set()


def test_a_challenger_that_hangs_parks_its_events(
    risk, relay, scoring, run_scorer, superuser, challenger_rules
):
    release, calls = threading.Event(), []

    def hangs(snapshot: dict) -> RuleResult:
        calls.append(snapshot)
        release.wait(60)
        return _declines_everything(snapshot)

    hung = replace(
        scoring,
        rule_set=challenger_rules("rules-hung", [hangs]),
        score_timeout_seconds=0.5,
    )
    decide(risk)
    decide(risk)
    relay.publish_all()
    run_scorer(hung)
    try:
        eventually(lambda: parked(superuser) == 2, timeout=30)
        assert len(calls) == 1, "a hung challenger holds one thread, not one for each event"
        assert shadows(superuser) == []
    finally:
        release.set()
    assert asyncio.run(shadow.redrive(hung)) == (2, 0)


def test_a_scorer_started_before_its_topic_exists_picks_it_up(
    scoring, run_scorer, superuser, kafka
):
    """On a fresh stack the scorer may start before the relay has created the topic."""
    servers = {"bootstrap.servers": kafka.get_bootstrap_server()}
    topic = f"risk.decisions-{uuid.uuid4().hex[:8]}"
    run_scorer(replace(scoring, topic=topic))
    time.sleep(3)  # it has subscribed to a topic that isn't there
    admin = AdminClient(servers)
    admin.create_topics([NewTopic(topic, 1, 1)])[topic].result(30)
    producer = Producer(servers)
    producer.produce(topic, value=b"{not json")
    producer.flush(30)

    eventually(lambda: parked(superuser) == 1)  # it read what arrived


def test_one_challengers_redrive_leaves_anothers_events_parked(
    risk, relay, scoring, run_scorer, superuser, challenger_rules
):
    first = replace(scoring, rule_set=challenger_rules("rules-next", [_crashes]))
    decide(risk)
    relay.publish_all()
    stop = run_scorer(first)
    eventually(lambda: parked(superuser) == 1)
    stop()

    other = replace(scoring, rule_set="rules-v3")
    assert asyncio.run(shadow.redrive(other)) == (0, 1)
    assert shadows(superuser) == []

    challenger_rules("rules-next", [_declines_everything])
    assert asyncio.run(shadow.redrive(first)) == (1, 0)
    assert [r["challenger"] for r in shadows(superuser)] == ["rules-next"]


def test_a_message_that_is_not_an_event_is_parked(
    risk, relay, scoring, run_scorer, superuser, kafka
):
    producer = Producer({"bootstrap.servers": kafka.get_bootstrap_server()})
    producer.produce(TOPIC, value=b"{not json", key=b"k", partition=0)
    producer.flush(30)
    run_scorer(scoring)

    eventually(lambda: parked(superuser) == 1)


def test_a_model_challenger_logs_its_score_and_top_contributions(
    risk, relay, scoring, run_scorer, superuser
):
    body = decide(risk)
    relay.publish_all()
    run_scorer(replace(scoring, model="fraud-v1"))

    [row] = eventually(lambda: shadows(superuser))
    entry = risk.client.get(f"/v1/decisions/{body['attempt_id']}").json()
    expected = models.load("fraud-v1").score(entry["snapshot"])
    assert row["challenger"] == "rules-v3+fraud-v1"
    assert row["model_version"] == "fraud-v1"
    assert row["score"] == pytest.approx(expected.score)
    contributions = [
        {"feature": c.feature, "log_odds": c.log_odds} for c in expected.top_contributions
    ]
    assert row["top_contributions"] == contributions
    # rules-v3 has no score thresholds, so the score proposes nothing
    assert (row["decision"], row["reason_codes"]) == ("approve", [])
    [event] = shadow_events(superuser)
    EVENT_SCHEMA.validate(event)
    assert event["model_version"] == "fraud-v1"
    assert event["score"] == row["score"]
    assert event["top_contributions"] == contributions


@pytest.mark.parametrize(
    ("threshold_for", "decision", "code"),
    [
        ("step_up", "step_up", "MODEL_SCORE_STEP_UP"),
        ("review", "review", "MODEL_SCORE_REVIEW"),
        ("decline", "decline", "MODEL_SCORE_DECLINE"),
    ],
)
def test_a_score_at_or_over_a_threshold_proposes_its_band(
    risk, relay, scoring, run_scorer, superuser, challenger_rules, threshold_for, decision, code
):
    thresholds = {"step_up": 2.0, "review": 2.0, "decline": 2.0} | {threshold_for: 0.0}
    decide(risk)
    relay.publish_all()
    version = challenger_rules("rules-scored", [], {"score_thresholds": thresholds})
    run_scorer(replace(scoring, rule_set=version, model="fraud-v1"))

    [row] = eventually(lambda: shadows(superuser))
    assert (row["decision"], row["reason_codes"]) == (decision, [code])


def test_batch_replay_covers_shadow_decisions(
    risk, relay, scoring, run_scorer, superuser, settings
):
    body = decide(risk)
    relay.publish_all()
    run_scorer(replace(scoring, model="fraud-v1"))
    eventually(lambda: shadows(superuser))
    mine = f"{body['attempt_id']} (rules-v3+fraud-v1)"

    def mismatches() -> list[str]:
        return [m for m in replay.replay_log(settings.database_url) if body["attempt_id"] in m]

    assert mismatches() == []
    for column, tampered in (("decision", "'decline'"), ("score", "score + 0.001")):
        [original] = superuser.execute(f"SELECT {column} FROM shadow_decision").fetchone()
        superuser.execute(f"UPDATE shadow_decision SET {column} = {tampered}")
        assert mismatches() == [mine], column
        superuser.execute(f"UPDATE shadow_decision SET {column} = %s", (original,))
        assert mismatches() == []


def test_a_scorer_needs_a_challenger(monkeypatch):
    monkeypatch.setenv("RISK_DATABASE_URL", "postgresql://nowhere/risk")
    monkeypatch.setenv("RISK_KAFKA_BOOTSTRAP_SERVERS", "nowhere:9092")
    monkeypatch.delenv("RISK_CHALLENGER_RULE_SET", raising=False)
    with pytest.raises(ValueError, match="RISK_CHALLENGER_RULE_SET"):
        ShadowSettings.from_env()
