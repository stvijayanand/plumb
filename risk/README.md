# Risk decision service

Plumb's risk decision service ([#146](https://github.com/stvijayanand/plumb/issues/146)): a Python FastAPI service. `POST /v1/decisions` decides an attempt, `GET /v1/decisions/{attempt_id}` reads the logged decision and `POST /v1/decisions/{attempt_id}/replay` replays it. Run its tests from this directory with `uv run python -m pytest`.

The property test (`tests/test_decisions_replay_property.py`) drives the API with random sequences and checks that every logged decision replays, is the most restrictive action fired and counted its attempt once. It runs a bounded, deterministic 100 examples and fails if any rule, decision value or re-ask goes unreached; run it with `--hypothesis-show-statistics` to see the counts.

## Fraud models

`risk.models` holds the released fraud models ([#173](https://github.com/stvijayanand/plumb/issues/173)): `models.load("fraud-v1").score(snapshot)` gives the fraud score and its top three contributions. No decision uses a score yet. Each version is frozen like a rule set: its files are hashed in `models/manifest.json`, CI fails if they change, and a changed model doesn't load. `tests/test_models.py` holds its scores to the ones from training, on x86 and ARM. Models come from [`ml/`](../ml/README.md).

## Metrics

`GET /metrics` serves Prometheus text. Each app keeps its own registry.

| Metric | Type | Labels | What it measures |
| --- | --- | --- | --- |
| `risk_decision_duration_seconds` | histogram | none | The decision endpoint's own server span, from request in to reply out, for each request answered with a decision (a replay of a logged attempt included; a 422 or 503 is not one). Design doc section 10's 50 ms risk budget is the `le="0.05"` bucket. |
| `risk_decisions_total` | counter | `decision` (`approve`, `step_up`, `review`, `decline`) | Decisions made and logged, by outcome. A replay of an attempt already decided is not a new decision. |
| `risk_rules_fired_total` | counter | `reason_code` | Rules that fired in those decisions, by reason code. |
| `risk_features_consumer_lag` | gauge | `partition` | Events on `payments` the features consumer's group has not committed. A parked event is committed, so it is not lag. `sum` it for the whole topic. |
| `risk_features_parked_events` | gauge | none | Events in the consumer's `dead_letter` table not yet redriven. |
| `risk_outbox_oldest_unpublished_age_seconds` | gauge | none | How long the oldest outbox row not yet published has waited, 0 if none is waiting. It rises while the relay or Kafka is down; ADR 0009 alerts above 60 s. |

The service reads the last three at scrape time, from Kafka and Postgres, so they stay true while the consumer or the relay is stopped. A value it can't read is left out, never reported as 0; so is the lag when `RISK_KAFKA_BOOTSTRAP_SERVERS` is unset or the topic doesn't exist yet. Alert on their absence as well as their value. `RISK_KAFKA_TIMEOUT_SECONDS` (default 2) bounds the lag read. After Redis is lost, the lag doesn't show the rebuild until the consumer first commits again.

## Features consumer

`risk consume` runs the features consumer (the same image, another command; the `risk-features` service in Compose). It reads `payments` in the consumer group `risk-features` and, for a `payment.updated` that went through (card *captured*, ACH *succeeded*), adds the payment method to the payer's paid-with set and the amount to the payer's last 50 amounts in Redis. A payment without a payer reference adds only to its payment method's own history. It dedupes through the `inbox` table and parks what it cannot apply in `dead_letter`; `risk redrive` applies the parked events again once the cause is fixed (exit status 1 if any still fail). When it starts and finds Redis empty, it empties the inbox and reads the topic from its start, rebuilding the last 30 days of history.

Configured by `RISK_DATABASE_URL`, `RISK_REDIS_URL` and `RISK_KAFKA_BOOTSTRAP_SERVERS`, and optionally `RISK_PAYMENTS_TOPIC` and `RISK_CONSUMER_GROUP`. The decision service takes the last three too, for the lag metric.

## Outbox relay

`risk relay` publishes the outbox to Kafka ([ADR 0009](../docs/adr/0009-transactional-outbox-to-kafka.md); the same image, another command; the `risk-relay` service in Compose). Every logged decision reaches `risk.decisions`, keyed by payment id, at least once and in order per payment. Rows are marked published only once Kafka has acknowledged them, and purged 7 days later. One relay is active at a time, under an advisory lock; a second one waits as a standby.

Configured by `RISK_RELAY_DATABASE_URL` (the `risk_relay` role) and `RISK_KAFKA_BOOTSTRAP_SERVERS`. It creates the topic, with 6 partitions, if it is missing.

The `risk_relay` role comes from `infra/postgres/init/02-risk.sql`, which runs only on an empty volume. The service's migrations need it, so a database created before the role existed must be recreated (`docker compose down -v`) or given the role by hand first.
