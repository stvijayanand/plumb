# Plumb

Payment orchestration, double-entry ledger and real-time risk decisioning for a B2B billing platform that collects invoice payments from payers on behalf of merchants.

> **Status:** Phases 1 to 3 are complete and Phase 4 (fraud model and review queue) has started. The ledger, payment orchestrator, PSP simulators and risk service run end to end with `docker compose up`. The Phase 3 gate was met at 50 payments/s ([load test](docs/load-test-phase3.md)). Payouts and reconciliation aren't built yet; the [Roadmap](#roadmap) has the detail. Where this README and the [design doc](docs/design-doc.md) differ, the design doc wins.

---

## What it does

- **Payment orchestration**: collects card and ACH payments from payers for merchants' invoices and moves the funds into the FBO account. Covers authorize, capture, refund, void and failed-payment retries.
- **Double-entry ledger**: the single source of truth for balances. Authorization holds are pending entries; every later money movement (capture, settlement, refunds, payouts, payout returns) is a posted entry.
- **Real-time risk decisioning**: a synchronous check in the authorization path returns approve, decline, review or step up. The merchant risk policy also sets each merchant's risk reserve percentage and places payout holds, based on refund rate, chargeback rate and account age.
- **Reconciliation and monitoring**: a daily three-way match against a simulated PSP settlement file, plus light compliance-style transaction monitoring.

Use the vocabulary in [`GLOSSARY.md`](GLOSSARY.md) in code, issues and docs, and avoid the synonyms it lists.

### Scope

| In scope | Out of scope |
| --- | --- |
| Card and ACH payments, refunds, voids, retries | Real card data (PSP test tokens and synthetic data only, to stay outside PCI scope) |
| Ledger as the source of truth for balances | A polished customer UI (a thin ops console for the review queue is enough) |
| Rules plus one ML model, with shadow mode and champion/challenger | Multi-currency and FX, real-time rails (RTP, FedNow), chargeback workflows (stretch goals) |
| Manual review queue whose outcomes become training labels | |
| Observability, SLOs, load tests and failure drills | |

---

## Architecture overview

The orchestrator owns every payment's state. Nothing moves until the risk service answers inside its latency budget. Everything downstream of the event stream is asynchronous, so review, reconciliation and training never slow the authorization path.

### Components

| # | Component | Language | Responsibility |
| --- | --- | --- | --- |
| 1 | Payment orchestrator | Java | Explicit state machine, one transition table each for card and ACH, with an unknown-outcome state for every PSP call (see the design doc). Idempotency keys on every write API. Unknown-outcome handling for PSP timeouts. Transactional outbox to Kafka. Health-based failover across two simulated PSPs. |
| 2 | Double-entry ledger | Java | Append-only journal where every entry's lines sum to zero. Corrections are reversing entries. Pending vs posted balances. Invariants enforced in the database and checked by property-based tests. |
| 3 | Risk decision service | Python | Hard latency budget; when it doesn't answer in time, the orchestrator applies a versioned fallback policy by payment method and amount. Rules at launch, plus one gradient-boosted model after shadow mode,, combined into a decision with reason codes. Shadow mode. Every decision stored with inputs, model version and rule version so it can be replayed. |
| 4 | Review queue and ops console | Python / TS | Transactions scored "review" stay authorized but not captured. Analysts decide against an SLA timer, with auto-void on expiry. Outcomes feed back as training labels. |
| 5 | Reconciliation and monitoring | Python batch | Daily three-way match of ledger, orchestrator records and PSP settlement file. Breaks are classified and ticketed, not silently fixed. |
| 6 | PSP simulator | Java | Deterministic by default, with a chaos mode: latency, timeout after success, duplicate and out-of-order webhooks, partial settlements. |
| 7 | Payouts and merchant risk policy | Java | Payout lifecycle `scheduled → initiated → sent → paid`, with a `returned` branch that puts the money back in available. A simulated bank rail sends ACH-style transfers that can be paid, delayed, or returned days later (e.g. closed account); returns are the payout equivalent of a PSP timeout after success. The merchant risk policy is deterministic, not a model: thresholds on refund rate, chargeback rate and account age set each merchant's reserve percentage and trigger payout holds. It acts on the available balance, outside the auth path. Only settled funds are eligible for payout. Cadence, delay after capture and reserve are per-merchant configuration in a table, by merchant tier: new merchants weekly at T+7 business days with a 10% reserve per capture released after 30 days, established merchants daily at T+2 business days with no reserve; the risk policy moves merchants between tiers. Payouts under $10 carry forward, business days are weekdays only, and the scheduler runs on a simulated clock so demos and tests can advance days. |

### Design principles

- **Illegal state transitions are rejected**, not logged.
- **A PSP timeout is an "unknown" outcome**, resolved by status query or webhook, never by blind retry.
- **State changes and their events commit in one transaction** (transactional outbox), then publish.
- **Same feature definitions online and offline** to avoid training/serving skew.
- **Money is never edited**: pending entries are never changed and posted entries are only reversed.

---

## Tech stack

| Layer | Technology | Why |
| --- | --- | --- |
| Payments core, ledger and payouts | Java 21, Spring Boot 4 | Default at banks, card networks and FinTechs; virtual threads suit I/O-heavy PSP calls |
| Primary store | PostgreSQL | Strong transactions and constraints |
| Events | Apache Kafka (KRaft) | Outbox publishing, feature pipelines, audit stream |
| Risk service | Python, FastAPI | Where fraud and risk ML teams work |
| Model | LightGBM or XGBoost, MLflow registry | Standard for tabular fraud; versioned, replayable models |
| Online features | Redis | Low-latency rolling counters in the auth path |
| Offline data | Parquet, DuckDB | Cheap local analytics and training sets |
| Observability | OpenTelemetry, Prometheus, Grafana | Traces across the auth path, SLO dashboards |
| Testing | JUnit + jqwik, Testcontainers, pytest, k6 | Invariants, real dependencies, load numbers |
| Deploy | Docker Compose locally; Terraform on AWS (one on-demand instance, destroyed after each demo) | Cloud supports the project without being the story; `demo-up` / `demo-down` scripts keep cost guarded |

---

## Planned project structure

```
plumb/
  docs/            # design doc, ADRs, runbooks, game-day reports, model card
  orchestrator/    # Java: payment API, state machine, PSP routing
  outbox/          # Java: the transactional outbox every Java module writes through
  ledger/          # Java: journal, accounts, balances, invariants
  payouts/         # Java: scheduler, bank rail simulator, merchant policy
  psp-simulator/   # Java: deterministic + chaos modes
  psp-stripe/      # Java: Stripe test-mode adapter (phase 5)
  risk/            # Python: decision API, rules, scoring, shadow mode
  features/        # Python: online and offline feature definitions
  ml/              # Python: training, evaluation, cost curves, MLflow
  recon/           # Python: settlement matching, monitoring rules
  console/         # thin review-queue UI
  infra/           # Compose, Terraform, Grafana dashboards
  loadtest/        # k6 scenarios
```

Of these, only `ledger/` (done, [#59](https://github.com/stvijayanand/plumb/issues/59)), `orchestrator/` (done, [#91](https://github.com/stvijayanand/plumb/issues/91), with PSP routing, [#122](https://github.com/stvijayanand/plumb/issues/122)), `outbox/` (writer and relay, [#92](https://github.com/stvijayanand/plumb/issues/92), [#121](https://github.com/stvijayanand/plumb/issues/121)), `psp-simulator/` (deterministic and chaos modes; settlement files come in [#67](https://github.com/stvijayanand/plumb/issues/67)) and `infra/postgres/` exist so far. See [Repository layout](#repository-layout) for what is in the repo today.

---

## Domain language

[`GLOSSARY.md`](GLOSSARY.md) defines the terms, grouped as:

| Group | Terms |
| --- | --- |
| Parties | Platform, Merchant, Payer |
| Money held | FBO account, Merchant payable, Risk reserve, Payout, Bank rail, Payouts in transit, Payout return, Unsettled balance, Available balance, Payout hold |
| Ledger | Pending entry, Posted entry |
| Risk | Feature snapshot, Decision log, Merchant risk policy, Merchant tier |

---

## Metrics and SLOs

Starting targets, to be tuned once load-test data exists.

| Area | Metric | Target |
| --- | --- | --- |
| Correctness | Ledger entries that don't sum to zero | 0, enforced |
| Correctness | Duplicate charges under concurrent retries | 0 |
| Latency | Risk decision, p99 | < 50 ms |
| Latency | Payment API, p99, excluding PSP time | < 250 ms |
| Availability | Auth path success when risk service is down | Per documented fail-open/closed policy |
| Reconciliation | Unexplained breaks after daily run | 0 open past 24 hours |
| Risk | Fraud caught; false-positive and approval rate | Report by count and by dollars |
| Risk | Share of transactions sent to review | Capped (e.g. 2%) to fit analyst capacity |

The headline risk result is a **cost curve**, not an accuracy score: total business cost at each score threshold (missed fraud including chargeback fees, false declines at lost margin, and review cost), with the chosen threshold marked and justified.

---

## Design doc and ADRs

The design doc, [`docs/design-doc.md`](docs/design-doc.md), describes the whole system and links each fork's one-page ADR in [`docs/adr/`](docs/adr/) (ADRs 0001–0015: ledger sub-accounts, merchant risk policy, deployment, ledger store, FBO funds, negative balances, idempotency, PSP interface, outbox, risk placement, launch scoring, risk fallback, payout schedule, payout delay, simulated clock). Its last section lists the questions still open.

---

## Roadmap

Five phases over 26 weeks. A phase starts only when the previous phase's gate is met. Phase 2 (ledger and idempotency) is the longest on purpose.

| Phase | Weeks | Build | Gate | Status |
| --- | --- | --- | --- | --- |
| 1. Foundations | 1–2 | Design doc v1, domain model, chart of accounts; monorepo, CI, Docker Compose stack; PSP simulator skeleton | Design doc reviewed by a peer or mentor | ✅ Done (design doc v1 reviewed, gate met; monorepo and CI built; Compose stack has Postgres and PSP A/B, other services join with the specs that need them; PSP simulator skeleton built, [#62](https://github.com/stvijayanand/plumb/issues/62)) |
| 2. Ledger + core | 3–8 | Double-entry ledger with database-enforced invariants; payment API, state machine, idempotency keys; transactional outbox to Kafka; PSP routing with health-based failover | Zero double postings under concurrent duplicate retries; property tests green | ✅ Done, gate met (ledger module done, [#59](https://github.com/stvijayanand/plumb/issues/59): property tests green and zero double postings under concurrent duplicate retries, [#80](https://github.com/stvijayanand/plumb/issues/80); outbox writer built, [#92](https://github.com/stvijayanand/plumb/issues/92); payment orchestrator done, [#91](https://github.com/stvijayanand/plumb/issues/91): zero double postings under concurrent duplicate retries at the API, and property tests green under PSP chaos, [#105](https://github.com/stvijayanand/plumb/issues/105); outbox relay to Kafka done, [#121](https://github.com/stvijayanand/plumb/issues/121); PSP routing with health-based failover done, [#122](https://github.com/stvijayanand/plumb/issues/122), and the property test green with chaos on both PSPs and failover between them, [#140](https://github.com/stvijayanand/plumb/issues/140)) |
| 3. Risk decisions v1 | 9–13 | Risk API in the auth path with a latency budget; rules engine and Redis online features; decision log with reason codes and replay | p99 within budget under load; any past decision is replayable; fail-open/fail-closed ADR written | ✅ Gate met ([#155](https://github.com/stvijayanand/plumb/issues/155), [report](docs/load-test-phase3.md)): at 50 payments/s on a t4g.xlarge, k6 off-box, payment API p99 163–205 ms (budget 250) and risk p99 29–41 ms (budget 50) in all three runs; card-testing bursts declined past the threshold; replay over the whole decision log exits 0; the fallback ADR is written |
| 4. Model + review | 14–19 | Model trained on public fraud data, tracked in MLflow; shadow mode with champion vs challenger; review queue with capture holds and label feedback | Cost curve and chosen threshold published; shadow-vs-live report written | 🚧 Started: specs [#169](https://github.com/stvijayanand/plumb/issues/169) (model, shadow mode) and [#170](https://github.com/stvijayanand/plumb/issues/170) (review queue, SLA, labels); `risk.decisions` relayed to Kafka ([#171](https://github.com/stvijayanand/plumb/issues/171)), training set built ([#172](https://github.com/stvijayanand/plumb/issues/172)), model `fraud-v1` trained and released ([#173](https://github.com/stvijayanand/plumb/issues/173)), shadow scorer running beside the live rules ([#174](https://github.com/stvijayanand/plumb/issues/174)), score thresholds chosen from the [cost curve](docs/cost-curve.md) ([#175](https://github.com/stvijayanand/plumb/issues/175)), [model card](docs/model-card.md) and [shadow-vs-live report](docs/shadow-vs-live-phase4.md) written ([#177](https://github.com/stvijayanand/plumb/issues/177)): on the held-out period the challenger passes the go-live test (go), which meets the gate; the review queue is still to build; the champion is still `rules-v3`, and no live decision uses the model yet |
| 5. Harden + publish | 20–26 | Payouts, bank rail simulator, merchant risk policy; reconciliation, monitoring rules, Stripe test-mode adapter; chaos drills, SLO dashboards, load tests; `demo-up` / `demo-down` scripts with cost guardrails; write-ups, demo video | Two game-day reports, two public posts, resume and LinkedIn live | ⬜ |

Planned documentation artifacts: design doc (RFC), ADRs, failure-mode table, two game-day reports, load-test report, model card and a decision-replay demo.

Stretch goals, in rough order: chargeback and dispute lifecycle, multi-currency ledger with FX, real-time rails, graph features for linked-account fraud rings.

---

## Repository layout

| Path | Contents |
| --- | --- |
| `GLOSSARY.md` | The domain language: parties, money held, ledger and risk terms |
| `Plumb-Outline.docx` | Project outline: scope, architecture, stack, build plan, metrics |
| `docs/design-doc.md` | Design doc v1 (RFC) |
| `docs/model-card.md` | The fraud model: data, license, features, evaluation, known biases and cost curve |
| `docs/shadow-vs-live-phase4.md` | The Phase 4 shadow report: champion against challenger on the held-out period, and the go or no-go |
| `docs/adr/` | Architecture decision records |
| `docs/agents/` | How coding agents use the issue tracker, triage labels and domain docs |
| `.claude/skills/`, `.agents/skills/` | Agent skills used to work on this repo |
| `skills-lock.json` | Pinned versions of the installed skills |
| `CLAUDE.md` | Entry point for coding agents |
| `settings.gradle.kts`, `gradle/`, `gradlew` | Gradle multi-project build; `gradle/libs.versions.toml` holds every dependency version |
| `build-logic/` | The `plumb.java-conventions` plugin every Java module applies (Java 21 toolchain, Spring Boot BOM, compiler and test settings), and `plumb.spring-boot-application` for runnable services (Spring Boot plugin, one executable jar) |
| `orchestrator/` | The payment orchestrator (done, [#91](https://github.com/stvijayanand/plumb/issues/91)): a Spring Boot service that imports the ledger and shares the `plumb` database. The admin API creates merchants; the payment API (`POST /payments`, `GET /payments/{id}`, API key as a bearer token, `Idempotency-Key` required) runs T1, the risk call (to the risk service over HTTP; `RiskStub` stands in for it in the orchestrator's tests), T2 (where the router picks the attempt's PSP: the method's first whose circuit isn't open), the PSP call through `PspGateway` and T3, and every later call on the attempt stays with its PSP; the capture worker captures authorized card payments; the sweeper resumes payments stuck past the idempotency lock; `POST /payments/{id}/void` and `/cancel` void a card authorization and cancel an ACH debit; `POST /payments/{id}/refunds` refunds a payment, and `GET /payments/{id}/refunds/{refundId}` reads a refund; `POST /webhooks/{psp}` stores signed PSP facts in the inbox, and the inbox worker applies them through the same apply-PSP-fact function; each change writes a `payments` event, and a contradictory fact a `break.raised` event; the outbox relay runs in it as one more worker and publishes them to Kafka. Its actuator exports `payments.create.duration`, the create-payment latency without the time spent in `PspGateway` calls (so a slow PSP doesn't move it), a timer in seconds with 0.5, 0.95 and 0.99 percentiles (`payments.create.duration.percentile?tag=phi:0.99`), and `risk.client.duration`, the risk client's latency per call, the same way; the relay lag is `outbox.oldest_unpublished_age` and each PSP's circuit state `psp.circuit.state`. Its tests run with the stub as the risk service (`plumb.orchestrator.risk.client=stub`) and drive the HTTP API against Testcontainers Postgres and Kafka and PSP A and PSP B started in the test JVM; `RandomApiSequencesTest` is the Phase 2 gate's property test under chaos on both PSPs, with attempts routed and failed over across them ([#105](https://github.com/stvijayanand/plumb/issues/105), [#140](https://github.com/stvijayanand/plumb/issues/140)), and checks the ledger's invariants with `LedgerInvariants`, a ledger test fixture |
| `outbox/` | The transactional outbox every Java module writes its events through ([ADR 0009](docs/adr/0009-transactional-outbox-to-kafka.md), [#92](https://github.com/stvijayanand/plumb/issues/92)): the `outbox` table in its own Flyway migrations and history table (run after the ledger's, before the application's own), the `Outbox` interface that appends an event as the last write of the caller's transaction, after validating its payload against its JSON Schema ([#126](https://github.com/stvijayanand/plumb/issues/126)), and the outbox relay that publishes unpublished rows to Kafka in id order, keyed by aggregate ([#125](https://github.com/stvijayanand/plumb/issues/125)), which an application runs by importing `OutboxRelayConfiguration`, with the purge of rows published more than 7 days ago and the relay lag gauge, `outbox.oldest_unpublished_age` ([#129](https://github.com/stvijayanand/plumb/issues/129)). `EventSchemaCompatibilityTest` keeps each schema additive within its major version, against the baselines in `src/test/event-schema-baselines` |
| `schemas/events/` | The JSON Schema of every event type, one file per type and major version (`<type>.v<n>.schema.json`), shared by producers and, later, consumers; the outbox module packages them and validates every payload on write ([ADR 0009](docs/adr/0009-transactional-outbox-to-kafka.md)) |
| `ledger/` | The double-entry ledger module ([#59](https://github.com/stvijayanand/plumb/issues/59)): the journal schema in its own Flyway migrations and history table, run first, and the `Ledger` interface that records business events. Accounts, authorization, void, expiry, capture, single-capture and batch settlement, maturation, refunds and payer ACH returns with the waterfall and due from merchant, and risk reserve release. jqwik property tests and a concurrency test check its invariants |
| `loadtest/` | The Phase 3 load test ([#155](https://github.com/stvijayanand/plumb/issues/155)): k6 scripts, the run and report scripts, and the results; the report is `docs/load-test-phase3.md` |
| `risk/` | The risk decision service ([#146](https://github.com/stvijayanand/plumb/issues/146)): a Python FastAPI service on `uv`, with its own `risk` database and role. Its [README](risk/README.md) lists its metrics and describes its features consumer, shadow scorer and outbox relay. `POST /v1/decisions` runs the live rule set (`rules-v3`, the five launch rules) on an attempt, logs the decision and its outbox row in one transaction before replying, and answers a repeated attempt id with the logged decision; `GET /v1/decisions/{attempt_id}` reads the log entry and `POST /v1/decisions/{attempt_id}/replay` replays it. Not part of the Gradle build; CI has its own Python job |
| `ml/` | The fraud model ([#169](https://github.com/stvijayanand/plumb/issues/169)), a Python project on `uv` that uses the risk service's feature definitions. It builds the training set from the Sparkov dataset, trains the model, tracks runs in a local MLflow store, releases a model to the risk service, chooses its score thresholds, and runs the held-out period through the service to compare challenger and champion (`uv run python -m fraud.replay_harness`, needs Docker, takes hours; its tests need Docker too); its [README](ml/README.md) has the dataset's license, hashes and mapping, and the model's metrics. Not part of the Gradle build; CI has its own job |
| `schemas/risk/` | The risk request and reply JSON Schemas (`decision.request.v1`, `decision.reply.v1`), shared by the risk service and the orchestrator's client |
| `psp-simulator/` | The PSP simulator: a Spring Boot service run as PSP A and PSP B, also built as a plain jar so the orchestrator's tests can start both instances in their JVM. Its [README](psp-simulator/README.md) describes the API, webhooks, admin API, scenario tokens and chaos profiles |
| `test-support/` | Test fixtures shared by every module: a Testcontainers Postgres with the role convention applied, and a Testcontainers Kafka with a reader for its topics |
| `infra/postgres/init/` | The Postgres role convention, used by Docker Compose and by tests |
| `infra/docker/extra-ca/` | Local CA certificates for Docker builds behind HTTPS-inspecting antivirus or proxies (git ignores the certificates) |
| `compose.yaml` | Local development stack: Postgres, Kafka, PSP A, PSP B and the orchestrator |
| `.github/workflows/build.yml` | CI: `./gradlew build` on every push and pull request |

---

## Build, test and run locally

You need a JDK (17 or later) to run Gradle, and Docker for the ledger's, outbox's and orchestrator's tests (Testcontainers starts Postgres, and Kafka for the outbox's and orchestrator's). Gradle uses a local JDK 21 if it finds one, and downloads one otherwise.

```sh
./gradlew build          # compile and run every test (Testcontainers starts Postgres and Kafka in Docker)
docker compose up -d     # Postgres on localhost:5432 (database plumb), Kafka on :9092, PSP A on :8081, PSP B on :8082, the orchestrator on :8080
```

Each Java module keeps its own Flyway migrations and history table: the ledger's run first, then the outbox's, then the orchestrator's. A development database created before [#93](https://github.com/stvijayanand/plumb/issues/93) needs `docker compose down -v` once, and so does one created before the outbox relay's role, `plumb_relay` ([#125](https://github.com/stvijayanand/plumb/issues/125)): the orchestrator won't start without it.

The orchestrator's outbox relay publishes every event to Kafka within about half a second. To watch a topic:

```sh
docker compose exec kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server localhost:9092 \
  --topic payments --from-beginning --formatter-property print.key=true
```

The relay's lag, the age in seconds of the oldest unpublished outbox row (0 when there is none), rises while Kafka is down and falls back once the relay catches up ([#129](https://github.com/stvijayanand/plumb/issues/129)):

```sh
curl -s localhost:8080/actuator/metrics/outbox.oldest_unpublished_age
```

To try a payment, create a merchant, then a payment with its API key; the capture worker captures it within a second:

```sh
curl -X POST localhost:8080/admin/merchants -H 'Content-Type: application/json' \
  -d '{"merchantId":"m-1","tier":"new","apiKey":"sk_dev_1"}'
curl -X POST localhost:8080/payments -H 'Authorization: Bearer sk_dev_1' -H 'Idempotency-Key: k-1' \
  -H 'Content-Type: application/json' \
  -d '{"amount":100000,"method":"card","pspToken":"card_ok","invoiceReference":"inv-1"}'
curl localhost:8080/payments/<id> -H 'Authorization: Bearer sk_dev_1'
```

The first `docker compose up` builds the PSP simulator and orchestrator images from [`psp-simulator/Dockerfile`](psp-simulator/Dockerfile) and [`orchestrator/Dockerfile`](orchestrator/Dockerfile); after changing either, run `docker compose up -d --build`. If Docker runs out of memory building both at once, build them one at a time first: `docker compose build psp-a`, then `docker compose build orchestrator`. If antivirus or a proxy inspects HTTPS on your machine, so downloads in the build fail with `PKIX path building failed`, put its root certificate in [`infra/docker/extra-ca/`](infra/docker/extra-ca/README.md). How to drive the simulators (admin API, scenario tokens, webhooks) is in [`psp-simulator/README.md`](psp-simulator/README.md).

**Postgres roles.** [`infra/postgres/init/01-roles.sql`](infra/postgres/init/01-roles.sql) runs when the database is first created, both in Docker Compose and in every test container:

| Role | Used by | Rights |
| --- | --- | --- |
| `plumb_migrator` | Flyway | Owns the `plumb` schema and every table in it |
| `plumb_app` | The application | Owns nothing; each module's migrations grant it only what it needs |
| `plumb_relay` | The outbox relay and its purge | Owns nothing; may read the outbox, set `published_at` and delete rows (the purge, [#129](https://github.com/stvijayanand/plumb/issues/129)), none of which the app role can |

Because the app role owns no table, it can't grant itself back a right a migration revoked (design doc section 5). In tests, `PlumbPostgres.registerProperties` (in `test-support`) wires Spring's data source to `plumb_app`, the outbox relay's to `plumb_relay` and Flyway to `plumb_migrator`. The passwords in the script are for local development and tests only. After changing the script, run `docker compose down -v` so it runs again.

---

## Contributing

Issues are tracked in [GitHub Issues](https://github.com/stvijayanand/plumb/issues). New issues start as `needs-triage`; the full label set is described in [`docs/agents/triage-labels.md`](docs/agents/triage-labels.md).

Before working in an area, read `GLOSSARY.md` and any ADRs in `docs/adr/` that touch it.

Keep this README current as the project moves through its phases. When a change alters what Plumb does, how the repo is laid out, or how to set up, build, run or test it, update the matching section here in the same change. Keep the **Status** note to a few sentences, and change it only when a phase starts or finishes: progress on single issues belongs in the Roadmap and the issues themselves.
