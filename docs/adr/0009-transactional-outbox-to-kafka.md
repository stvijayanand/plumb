---
status: accepted
---

# Events reach Kafka only through a transactional outbox, relayed by polling, delivered at least once

Payment, ledger, payout and risk events feed Plumb's asynchronous consumers: the review queue, reconciliation, the feature pipelines and training. Publishing them straight to Kafka from a request handler would be a dual write. A send that fails after the commit loses an event, and a send that succeeds before a rollback publishes one that never happened. Instead, every event is an **outbox** row written in the same Postgres transaction as the state change that caused it ([ADR 0004](0004-postgres-ledger-journal.md) already commits the posting, the payment state and the outbox row together). A relay then copies the rows to Kafka. No code calls a Kafka producer from inside a request, so a Kafka outage never touches the auth path: payments keep committing and events queue in Postgres.

## Publishing

- **One outbox per database.** The orchestrator, ledger and payouts modules share one Postgres database and one `outbox` table.
  *Amended after [Orchestrator: outbox module; the ledger writes its own ledger.entries events](https://github.com/stvijayanand/plumb/issues/92):* the table and its writer live in an `outbox` module that every Java module writes through, with its own Flyway migrations and history table (`outbox_schema_history`). *(Since [#93](https://github.com/stvijayanand/plumb/issues/93): every module's migrations have their own folder and history table and run before the application's own: the ledger's, then the outbox's, then the orchestrator's.)* **The ledger writes its own `ledger.entries` rows**, never its callers: one event for each entry it actually writes (pending, posted, void or late capture), as the last write of the recording, and none for a replay or a call that finds its pending entry already closed. So every entry has exactly one event, whichever module records it. The event's aggregate is the entry's merchant's ledger (`aggregate_type` `ledger`, `aggregate_id` the merchant id, or `platform` for an entry that touches no merchant account), which is also its key. The outbox keeps each aggregate's latest `aggregate_version` in a row it bumps on append; that row lock, held to commit, is the aggregate's row lock below. When one call appends for several aggregates, it locks their rows in (type, id) order. `occurred_at` comes from the clock the application supplies, the simulated clock of ADR 0015. Two parts of the envelope wait for later work: `traceparent` is empty until tracing exists, and payloads are validated against their JSON Schema from when the relay ships, before any consumer reads them. The Python risk service writes each decision, live or shadow, to its decision log in its own database with an outbox row in the same transaction, and runs its own relay with the same envelope. The decision commits before the risk service responds, so a decision the orchestrator timed out on is still logged. A fail-open or fail-closed fallback is the orchestrator's fact and goes out as a `payments` event.
- **Polling relay.** The relay selects `WHERE published_at IS NULL ORDER BY id LIMIT n FOR UPDATE SKIP LOCKED`, sends the rows, then sets `published_at`. It selects rows not yet published rather than rows after a high-water mark, so a row whose transaction commits late is picked up on the next poll. This is the sequence-gap trap of ADR 0004, avoided. A single active relay holds a Postgres advisory lock, and any second instance waits as a standby.
- **Retention and lag.** Published rows are purged after 7 days and are kept only for debugging. Backfills replay from the source tables, not the outbox. The relay exports the age of the oldest unpublished row, and an alert fires above 60 s.

## Topics and ordering

| Topic | Carries | Key |
| --- | --- | --- |
| `payments` | payment, attempt and refund events | payment id |
| `ledger.entries` | every pending, posted and void entry, with its lines | merchant id (`platform` for platform-only entries) |
| `payouts` | payout lifecycle events | merchant id |
| `risk.decisions` | live and shadow decisions | payment id |

Order is guaranteed **per key only**, never across keys or topics. It holds because the outbox insert is the **last write** in its transaction. The row id is then taken after the aggregate's row lock, so ids for one aggregate follow commit order. The relay sends rows in id order, and the idempotent producer keeps that order across retries. Consumers that join topics, such as reconciliation, must accept either arrival order.

## Envelope

Every event carries `event_id`, `type`, `schema_version`, `aggregate_type`, `aggregate_id`, `aggregate_version`, `occurred_at` (on the simulated clock), `traceparent` and `payload`.

- `event_id` is derived from the business event, so a redrive or a resend produces the same id. For a ledger entry it is the entry id from ADR 0004.
- `aggregate_version` increases by one per aggregate, so a consumer can detect a gap or a stale event.
- Payloads are JSON, validated against a versioned JSON Schema in the repo when the outbox row is written, and contract-tested from Java and Python. Changes within a major `schema_version` are additive only.
- Events are **fat**: they carry everything their consumers need, such as an entry's lines and a payment's amount, method, merchant, payer and PSP reference. No consumer calls back into another service or reads its database, and a replay sees the facts as they were at the time.

## Consuming

- **At least once.** The relay can crash between sending a row and marking it published, so consumers will see duplicates. Producers run with `enable.idempotence` and `acks=all`. A consumer with side effects dedupes through its own **inbox** table with `UNIQUE(event_id)`, written in the same transaction as the side effect, which is the shape of the PSP-fact inbox in [ADR 0008](0008-one-psp-interface-simulator-first.md). A consumer whose writes are already idempotent upserts may skip the inbox. Offsets are committed only after the inbox transaction commits.
- **Halt or park, declared per consumer.** Transient errors are retried with backoff. A persistent failure means a bug, since payloads were validated on write, and each consumer declares what happens next:
  - **Halt.** Stop the partition, keep the offset and alert. This is for consumers that act on money or payment state, such as reconciliation and the review queue. Skipping one event breaks per-key order and leads to wrong actions, such as a capture after a void or a match against a missing entry.
  - **Park.** Write the event and its error to the consumer's **dead-letter** table, alert, and carry on. This is for consumers that tolerate disorder and gaps because they aggregate and can rebuild: the offline feature pipeline, the training label builder and analytics. A **redrive** command replays parked events once the bug is fixed. Deterministic event ids and the inbox make a second redrive harmless.
- **Kafka is a transport, not the record.** Topics keep 30 days of events. The ledger journal, payment records and risk decision log in Postgres are authoritative, and the audit story rests on them. A consumer is rebuilt by a backfill from Postgres, not by replaying from offset 0.

## Considered options

- **Direct publishing from the handler.** Rejected: it is a dual write that loses or invents events, and it puts Kafka in the auth path.
- **Debezium CDC from the WAL.** It reads in commit order and adds almost no latency. Rejected for now: it adds another JVM container (Kafka Connect plus Debezium) to the single 16 GB box of [ADR 0003](0003-single-instance-demo-deployment.md), its replication slot fills the disk with WAL if Connect stalls, and every consumer is asynchronous anyway, so polling latency doesn't matter. Debezium is the named switch if load tests show relay lag or poll load.
- **Kafka transactions for exactly-once delivery.** Rejected: they cover Kafka to Kafka, not the hop from Postgres to Kafka. Exactly-once *effect* comes from the consumer inbox.
- **Avro with a Schema Registry.** Rejected: another container and more ceremony than a single-developer system needs. JSON Schemas in the repo with contract tests give the same compatibility check.
- **Thin events with callbacks.** Rejected: they couple the Python consumers to the Java services, and a replay would read today's state instead of the state at the time.
- **A dead-letter queue for every consumer.** Rejected: parking one event and carrying on breaks per-key order, which is exactly what reconciliation and the review queue depend on.
- **Park the whole key.** Once one event is parked, every later event with the same key is parked too, which keeps per-key order with a dead-letter queue. Not needed: the consumers that need order can afford to halt, and the ones that park don't need order. A halt costs delay, not correctness, and parking the whole key would make each consumer keep a set of parked keys, check every event against it, and redrive a key's events in order without racing new ones. The exception to watch is the review queue: a held card payment is voided automatically when its review SLA expires, and a halt stalls a whole partition. **If a halt can outlast the review SLA, the review queue switches to parking the whole key**, so a bad event delays one payment instead of voiding a partition's worth. The review-queue design checks this once the SLA is chosen.
