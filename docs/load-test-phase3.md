# Phase 3 load test: the risk decision service in the auth path

The Phase 3 gate ([#146](https://github.com/stvijayanand/plumb/issues/146), [#155](https://github.com/stvijayanand/plumb/issues/155)) asks for two things: p99 within budget under load, and any decision replayable.

**Result: the gate is met at 50 payments/s.** Results from the planned environment (a t4g.xlarge stack host, k6 on a separate host in the same availability zone):

- **Latency:** in all three 50/s runs, the payment API p99 excluding PSP time was 163, 205 and 182 ms (budget 250 ms), and the risk server p99 was 29, 41 and 31 ms (budget 50 ms). Each run's risk sample count matches its API count.
- **Card-testing bursts:** past the velocity threshold, 548 of 549 attempts were declined at 50/s, and none before it.
- **Replay:** batch replay over the whole decision log (78,225 decisions) exited 0.
- **75/s:** the budgets no longer hold. The first limit is the orchestrator's Postgres path, not the risk service.

These are **relative measurements in a stated reference environment**, not a claim of production capacity. The numbers belong to this host, this Compose stack and this traffic mix.

## Environment (design doc section 13, rule 1)

| | |
| --- | --- |
| Stack host | AWS EC2 **t4g.xlarge** (4 vCPU Graviton2, 16 GiB), **CPU credits: unlimited**, so no credit throttling during the run; us-west-2a, on demand; Ubuntu 24.04.5 LTS (kernel 7.0.0-1021-aws), 30 GB gp3 |
| Load generator host | AWS EC2 **c7g.large** (2 vCPU Graviton3, 4 GiB) in the same subnet; **k6 off-box**, as the design doc asks: k6 v1.4.0 binary (linux arm64), `constant-arrival-rate` executors, reaching the stack over its private IP |
| Container runtime | Docker Engine 29.10.2 on the stack host; all images linux/arm64, built on the host |
| Placement | All of the stack on the one host, in Docker Compose: Postgres, Kafka, Redis, PSP A and B, the orchestrator, the risk service and the features consumer |
| Kafka | `apache/kafka:4.4.0`, one broker (KRaft), 512 MB heap, no replication |
| Postgres | `postgres:18`, one instance, no replication, default settings |
| Redis | `redis:8`, no persistence |
| Orchestrator | Spring Boot 4.2.0, Java 21 (`eclipse-temurin:21-jre`), virtual threads, default heap, 1 instance |
| Risk service | Python 3.13, FastAPI under one uvicorn worker, rule set `rules-v3`, 1 instance |
| Code | `main` at 3401002 (the merge of [#165](https://github.com/stvijayanand/plumb/pull/165)), cloned onto both hosts |
| Run | started 2026-12-30T01:49:37Z, by [`loadtest/aws-wizard.sh`](../loadtest/aws-wizard.sh); both hosts terminated afterwards |

What skews the numbers:
- **Deflating p99:** one broker, no replication, and all services on one host, so service-to-service calls never leave it.
- **Inflating p99:** every service shares 4 vCPUs. Postgres, Kafka and the orchestrator compete for them (see the CPU column below).

## Method

- **Seeding** ([`loadtest/k6/seed.js`](../loadtest/k6/seed.js)):
  - 4 merchants and their API keys, created through the admin API.
  - 3,000 returning payers, each with 3 real card payments that went through (authorized, then captured by the capture worker). From these, the features consumer learned each payer's payment method and amounts on the `payments` topic.
  - The run waits until the consumer has caught up (lag 0) before measuring.
- **Mix** ([`loadtest/k6/payments.js`](../loadtest/k6/payments.js)):
  - Genuine payers: card (70%) and ACH (30%), some foreign cards (GEO_MISMATCH) and some large amounts.
  - Returning payers with an anomalous amount or a new payment method (AMOUNT_ANOMALY, NEW_PAYMENT_METHOD_LARGE_AMOUNT).
  - Card-testing bursts: 12 attempts on one card, one burst per 50 genuine payments (clamped to one burst per 10 s at 10/s).
  - Every run produced approve, step_up, review and decline decisions, except that 10/s, 25/s and 50/s run 1 had no review.
- **Rates:**
  - A constant arrival rate of 10, 25, 50, 75, 100 and 150 genuine payments/s, plus the bursts.
  - Each run lasts 60 s; 3 rounds over all the rates.
  - A 60 s warm-up at 25/s first, which isn't measured.
  - Each run's figures are the difference between metric scrapes taken before and after it.
- **Latencies** come from the services' own metrics, never from k6's client timings:
  - *Payment API excluding PSP time*: the orchestrator's `payments.create.duration` timer (its create request minus its `PspGateway` calls). It is a Micrometer timer with a percentile histogram, read from `/actuator/prometheus`.
  - *Risk server span*: the risk service's `risk_decision_duration_seconds` histogram, read from `/metrics`.
  - Quantiles are interpolated inside histogram buckets, so p99.9 is coarse where buckets are wide. Sample counts are the histogram counts.

## Results

All times are in milliseconds.
- **Dropped:** iterations k6 couldn't start on time, because every one of its VUs was waiting on a slow reply.
- **Peak CPU:** from `docker stats` on the stack host, where 100 means one core; the host has 4.

| Rate (/s) | Run | Samples (API / risk) | API p50 | p95 | p99 | p99.9 | Risk p50 | p95 | p99 | p99.9 | Dropped | Peak CPU % (top 3) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 10 | 1 | 745 / 745 | 34 | 59 | 104 | 252 | 7 | 14 | 20 | 53 | 0 | kafka 181, postgres 139, orchestrator 75 |
| 10 | 2 | 745 / 2527 | 44 | 74 | 106 | 336 | 4 | 14 | 19 | 47 | 0 | kafka 192, postgres 130, risk-features 62 |
| 10 | 3 | 756 / 756 | 41 | 70 | 105 | 380 | 9 | 15 | 23 | 52 | 0 | kafka 178, postgres 145, orchestrator 92 |
| 25 | 1 | 1872 / 1872 | 35 | 63 | 97 | 192 | 8 | 14 | 20 | 31 | 0 | kafka 156, postgres 146, orchestrator 125 |
| 25 | 2 | 1873 / 1873 | 45 | 82 | 113 | 249 | 9 | 16 | 25 | 46 | 0 | kafka 150, postgres 138, orchestrator 79 |
| 25 | 3 | 1860 / 1860 | 45 | 83 | 166 | 513 | 9 | 17 | 27 | 79 | 1 | postgres 149, kafka 147, orchestrator 78 |
| **50** | **1** | 3729 / 3723 | 45 | 102 | **163** | 578 | 9 | 18 | **29** | 127 | 4 | postgres 152, kafka 135, orchestrator 120 |
| **50** | **2** | 3733 / 3732 | 69 | 148 | **205** | 364 | 13 | 25 | **41** | 119 | 0 | postgres 142, kafka 122, orchestrator 104 |
| **50** | **3** | 3733 / 3732 | 58 | 122 | **182** | 316 | 11 | 22 | **31** | 113 | 0 | postgres 171, kafka 126, orchestrator 105 |
| 75 | 1 | 5119 / 5132 | 899 | 2106 | 2840 | 3684 | 23 | 47 | 71 | 177 | 114 | orchestrator 136, postgres 135, kafka 116 |
| 75 | 2 | 5575 / 5575 | 93 | 239 | 355 | 616 | 15 | 32 | 42 | 73 | 6 | postgres 206, orchestrator 124, kafka 106 |
| 75 | 3 | 5587 / 5580 | 99 | 308 | 486 | 725 | 16 | 36 | 74 | 135 | 6 | postgres 198, orchestrator 129, kafka 107 |
| 100 | 1 | 6281 / 6077 | 1138 | 2439 | 3430 | 5198 | 23 | 48 | 74 | 133 | 162 | postgres 159, kafka 156, orchestrator 124 |
| 100 | 2 | 6943 / 5713 | 511 | 1766 | 2563 | 3724 | 22 | 56 | 79 | 138 | 154 | postgres 191, orchestrator 129, kafka 116 |
| 100 | 3 | 7206 / 5784 | 340 | 1408 | 2124 | 2811 | 21 | 45 | 70 | 139 | 119 | postgres 195, orchestrator 154, kafka 128 |
| 150 | 1 | 6972 / 4839 | 1520 | 3681 | 5345 | 6390 | 24 | 57 | 99 | 147 | 297 | orchestrator 270, postgres 179, kafka 107 |
| 150 | 2 | 7205 / 5232 | 1542 | 3516 | 5204 | 5717 | 26 | 56 | 92 | 145 | 285 | postgres 178, orchestrator 131, kafka 128 |
| 150 | 3 | 6973 / 5128 | 1613 | 3746 | 5237 | 5697 | 26 | 53 | 84 | 141 | 298 | postgres 159, orchestrator 151, kafka 116 |

Genuine payments answered 2xx versus 503:

| Rate (/s) | Run 1 | Run 2 | Run 3 |
| --- | --- | --- | --- |
| 10, 25, 50 | all 2xx | all 2xx | all 2xx |
| 75 | 3,891 / 502 | all 2xx | all 2xx |
| 100 | 4,365 / 1,492 | 5,367 / 487 | 5,710 / 176 |
| 150 | 3,600 / 5,145 | 3,776 / 4,978 | 3,408 / 5,335 |

| Rate (/s) | Run | Burst attempts from the 10th | Declined | Attempts 1-9 declined | Risk decisions (approve / step_up / review / decline) |
| --- | --- | --- | --- | --- | --- |
| 10 | 1 | 36 | 36 | 0 | 585 / 124 / 0 / 36 |
| 10 | 2 | 36 | 36 | 0 | 795 / 157 / 4 / 39 |
| 10 | 3 | 39 | 39 | 0 | 605 / 106 / 6 / 39 |
| 25 | 1 | 93 | 93 | 0 | 1451 / 328 / 0 / 93 |
| 25 | 2 | 93 | 93 | 0 | 1504 / 263 / 13 / 93 |
| 25 | 3 | 90 | 90 | 0 | 1487 / 269 / 14 / 90 |
| 50 | 1 | 183 | 182 | 0 | 2897 / 644 / 0 / 182 |
| 50 | 2 | 183 | 183 | 0 | 2992 / 528 / 29 / 183 |
| 50 | 3 | 183 | 183 | 0 | 3007 / 517 / 25 / 183 |
| 75 | 1 | 252 | 177 | 0 | 3954 / 891 / 1 / 194 |
| 75 | 2 | 270 | 270 | 0 | 4478 / 785 / 42 / 270 |
| 75 | 3 | 273 | 272 | 0 | 4504 / 756 / 47 / 273 |
| 100 | 1 | 309 | 144 | 0 | 4802 / 1020 / 15 / 158 |
| 100 | 2 | 339 | 224 | 0 | 4639 / 811 / 37 / 226 |
| 100 | 3 | 351 | 224 | 0 | 4769 / 743 / 46 / 226 |
| 150 | 1 | 420 | 2 | 0 | 4146 / 652 / 25 / 3 |
| 150 | 2 | 429 | 49 | 0 | 4447 / 685 / 45 / 49 |
| 150 | 3 | 420 | 3 | 0 | 4422 / 647 / 39 / 3 |

**When the risk sample count is clean.** Read a run's risk server percentiles only where its risk sample count is close to its API count. Two cases break that:
- **From 100/s:** the risk sample count falls below the API count, because many payments end in a 503 before their risk call completes.
- **10/s run 2:** its 2,527 risk samples include the backlog the 150/s run before it left behind.

All three 50/s runs are clean.

### Throughput versus p99

Medians over the three runs. Accepted is the payment API sample count divided by 60 s, bursts included.

| Offered rate (/s) | Accepted (/s) | API p99 (ms) | Risk p99 (ms) | What happened |
| --- | --- | --- | --- | --- |
| 10 | 12 | 105 | 20 | Well within both budgets |
| 25 | 31 | 113 | 25 | Within both budgets |
| **50** | **62** | **182** | **31** | **Within both budgets in every run; the chosen rate** |
| 75 | 93 | 486 | 71 | Over both budgets; run 1 has 114 dropped iterations and 502 genuine payments answered 503 |
| 100 | 116 | 2,563 | 74 | Backlog: the API p50 reaches 0.3 to 1.1 s, 176 to 1,492 genuine payments answered 503 per run |
| 150 | 116 | 5,237 | 92 | Plateau: no more accepted than at 100/s; more than half the genuine payments answered 503 |

How the curve bends:
- **50 to 75/s:** the p95 roughly doubles, from 102–148 ms to 239–308 ms (2.1 s in run 1).
- **Above 75/s:** it breaks.
- **Plateau:** accepted throughput levels off at about 116–120 payments/s, whatever is offered.

### What saturated first

The orchestrator's Postgres path saturated first, at 75/s. The risk service didn't. The evidence:

1. **503s at 75/s.** Run 1 at 75/s is where genuine payments first get 503s: 502 of them. For a create request, the orchestrator answers 503 when Postgres stalls (a pool wait over 1 s, a lock over 2 s or a statement over 5 s; design doc section 10), or with `psp_unavailable` when every PSP's circuit is open. The k6 counter doesn't separate the two. But the PSP simulators peaked at 10 to 54% of one core, and the 503s grow with the rate. So they're very likely Postgres stalls.
2. **Postgres CPU.** Postgres is the busiest container from 50/s up: 142 to 206% at its peak. Next come the orchestrator (104 to 270%) and Kafka (106 to 156%), all on 4 vCPUs. That makes it a mix of database contention and the host's CPU, not one container on its own.
3. **The risk service isn't the limit.** It peaked at 46 to 52% of one core at 50/s and at 73% at 150/s. Its p99 does cross 50 ms at 75/s in two runs of three (71, 42 and 74 ms), at the same step where the API breaks. Its p99 then grows slowly: 92 ms at 150/s, against more than 5 s for the API. It's a single uvicorn worker, so it shares the host's CPU and is slowed by the same contention. But it doesn't cause the collapse.

This run doesn't separate Postgres lock contention (the hot-account question in design doc section 13) from plain CPU contention. Two things would: T3's span and Postgres statement statistics, and the same-box comparison with the risk call bypassed (design doc rule 5). Neither was taken in this run.

Kafka's CPU is high even at 10/s (178 to 192%). That is the broker under the outbox relay and the features consumer, not traffic volume: it falls slightly as the rate rises.

## The card-testing scenario

Each burst is 12 attempts on one card, so attempts 10 to 12 are past the velocity limit (`VELOCITY_EXTREME` at 10 attempts on a payment method).

**Up to 50/s:** on top of the mixed genuine traffic,
- At 10/s and 25/s, every attempt past the threshold was declined in all six runs (387 of 387).
- At 50/s, 548 of 549 were declined.
- None of attempts 1 to 9 was ever declined.

The one miss is in 50/s run 1. That run has 3,729 API samples but 3,723 risk decisions, so 6 payments got no decision from the risk service and were decided by the fallback policy. A fallback attempt doesn't add to the risk service's velocity count. So if one of the burst's first 9 attempts was among those 6, the 10th attempt was only the 9th the risk service counted. That is the likely explanation, though the run doesn't show which attempts were involved.

**From 75/s:** declines fall off where payments get 503s or fall back (ADR 0012: the fallback policy doesn't count velocity). For example, 75/s run 1 declined 177 of 252, and 150/s declined only 2 to 49 of about 420. So the scenario holds while the stack holds its latency budget, and fails exactly where the budget fails.

## Replay

After the three rounds, `python -m risk.replay` ran over the whole decision log and exited 0 with `0 mismatched decision(s)`. The log held 78,225 decisions, counted by `run.py` from `risk.decision`, seeding and warm-up included. Rule set `rules-v3`, evaluated on every logged snapshot, gave the logged decision and reason codes.

## Gate

| Criterion | Result |
| --- | --- |
| Payment API p99 excluding PSP time under 250 ms at the chosen rate | **Met** at 50/s: 163, 205, 182 ms |
| Risk server p99 under 50 ms | **Met** at 50/s: 29, 41, 31 ms, with clean sample counts |
| Card-testing bursts declined after the threshold under load | **Met** at 50/s: 548 of 549 declined, none before the threshold; the one miss is likely a fallback earlier in the burst (above) |
| Replay over the whole decision log exits 0 | **Met**: 78,225 decisions, exit code 0 |

**The Phase 3 gate is met at 50 payments/s on this reference environment.** At 75/s it is not, and the first thing to saturate is the orchestrator's Postgres path.

What would raise the limit, in the order I'd look:
1. Read T3's span and Postgres statement statistics at 75/s, to tell lock contention from CPU.
2. Put Postgres on its own host, so it no longer shares 4 vCPUs with the orchestrator and Kafka.
3. Run the risk service with more than one worker.
4. Run the same-box comparison with the risk call bypassed (design doc rule 5).

## Reproducing

On AWS, which is how this report was produced: `bash loadtest/aws-wizard.sh`. It provisions both hosts, runs the test and copies the results back. See [`loadtest/README.md`](../loadtest/README.md).

The same run by hand, from a k6 host that can SSH to the stack host:

```
python3 loadtest/run.py --k6 binary --stack-url http://<stack private ip> --stack-ssh ubuntu@<stack private ip> --stack-dir '~/plumb' \
  --steps 10,25,50,75,100,150 --runs 3 --duration 60 --warmup 60 --warmup-rate 25
python3 loadtest/report.py loadtest/results/<stamp>/report.json
```

This report's numbers are in [`loadtest/results/20261230T014937Z/report.json`](../loadtest/results/20261230T014937Z/report.json), with the run log beside it.

Limitations:
- **Runs weren't isolated:** 10 s between runs, so a saturated run leaves a backlog for the next (see 10/s run 2).
- **k6 host CPU wasn't sampled.** k6's dropped iterations from 75/s are its VUs all waiting on slow replies (up to 600 VUs at 150/s), not a k6 limit, but the run doesn't record the host's CPU.
- **Not tested:** single instances only, no replication, and no network hop between services.

## Earlier run: the test laptop

An earlier run, on a laptop with everything (k6 included) in a Docker Desktop VM with 8 vCPUs and 1.9 GiB of memory, did not meet the budgets even at 10/s:
- **10/s:** API p99 91, 109 and 275 ms.
- **From 50/s:** the risk circuit opened in most runs.
- **Replay:** exited 0.

Its numbers are in [`loadtest/results/20261226T204548Z/report.json`](../loadtest/results/20261226T204548Z/report.json). The difference between the two runs is mostly the laptop's memory limit and its co-located load generator, not the design.
