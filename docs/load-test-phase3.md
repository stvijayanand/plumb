# Phase 3 load test: the risk decision service in the auth path

The Phase 3 gate ([#146](https://github.com/stvijayanand/plumb/issues/146), [#155](https://github.com/stvijayanand/plumb/issues/155)) asks for two things: p99 within budget under load, and any decision replayable.

**Result: the gate stays open.** Replay is met: batch replay over the whole decision log exits 0. The latency budgets are not met at any rate that held steady on this machine. At the lowest rate (10 payments/s), which I take as the chosen rate for this report, the payment API p99 was under 250 ms in two of three runs (91, 109 and 275 ms), so the API budget is not met, and the risk server p99 was 24, 26 and 48 ms (but only run 1's risk sample count matches the API's, so only that run is clean evidence); from 25/s up the p99s are over budget in most runs, and from 50/s the orchestrator's risk circuit breaker opens in most runs, so the risk service stops being asked and the fallback policy decides.

These are **relative measurements in a stated reference environment**, not absolute capacity: this is a laptop with Docker Desktop's small VM, not the t4g.xlarge the design doc plans (section 13), and everything including k6 shares it.

## Environment (design doc section 13, rule 1)

| | |
| --- | --- |
| Machine | Windows 11 Home laptop, Intel Core i5-1135G7 (4 cores, 8 threads), 31.6 GB RAM, not a burstable cloud instance (no credit mode applies) |
| Container runtime | Docker Desktop (engine 29.10.1, linuxkit kernel 7.0.14), **VM limit: 8 vCPUs and only 1.9 GiB of memory** shared by all containers |
| Placement | Everything co-located in that one VM: Postgres, Kafka, Redis, PSP A and B, the orchestrator, the risk service, the features consumer **and k6** (run in a container on the Compose network; the design doc asks for k6 off-box, which was not possible here) |
| Kafka | `apache/kafka:4.4.0`, one broker (KRaft), 512 MB heap, no replication |
| Postgres | `postgres:18`, one instance, no replication, default settings |
| Redis | `redis:8`, no persistence |
| Orchestrator | Spring Boot 4.2.0, Java 21 (`eclipse-temurin:21-jre`), virtual threads, default heap, 1 instance |
| Risk service | Python 3.13, FastAPI under one uvicorn worker, rule set `rules-v3`, 1 instance |
| Load generator | `grafana/k6:1.4.0`, `constant-arrival-rate` executors |
| Code | commit 4c45868 on branch `risk/154-replay-property-test` (parent 60f34fc) |

The 1.9 GiB VM memory is the most important caveat: the stack used about 1.1 GiB idle, so memory pressure and a small page cache probably cost more here than on the planned 16 GB host. Co-locating k6 and sharing a laptop's cores inflate p99; localhost networking, no replication and a single broker deflate it.

## Method

- **Seeding** ([`loadtest/k6/seed.js`](../loadtest/k6/seed.js)): 4 merchants and their API keys through the admin API, then 3,000 returning payers, each with 3 real card payments that went through (authorized, then captured by the capture worker), so the features consumer learned each payer's payment method and amounts from the `payments` topic. The run waits for the consumer to catch up before measuring.
- **Mix** ([`loadtest/k6/payments.js`](../loadtest/k6/payments.js)): mostly genuine payers, card (70%) and ACH (30%), with some foreign cards (GEO_MISMATCH), some large amounts, returning payers with an anomalous amount or a new payment method (AMOUNT_ANOMALY, NEW_PAYMENT_METHOD_LARGE_AMOUNT), plus card-testing bursts of 12 attempts on one card at one burst per 50 genuine payments (clamped to one burst per 10 s at 10/s, so about one per 100 genuine payments there). In the 10/s runs the decisions include approve, step_up, review and decline (table below), and the reason codes seen include VELOCITY_ELEVATED, VELOCITY_EXTREME, GEO_MISMATCH and NEW_PAYMENT_METHOD_LARGE_AMOUNT; AMOUNT_ANOMALY fires rarely (5 to 13 review decisions per run).
- **Rates**: a constant arrival rate of 10, 25, 50, 75, 100 and 150 genuine payments/s (plus the bursts), 60 s per run, 3 rounds over all rates, and a 60 s warm-up at 25/s that is not measured. Each run's figures are the difference between metric scrapes before and after it.
- **Latencies** come from the services' own metrics, never k6's client timings:
  - *Payment API excluding PSP time*: the orchestrator's `payments.create.duration` (its create request minus its `PspGateway` calls), a Micrometer timer with a percentile histogram on `/actuator/prometheus`.
  - *Risk server span*: the risk service's `risk_decision_duration_seconds` histogram on `/metrics`.
  - Quantiles are interpolated inside histogram buckets, so p99.9 is coarse where buckets are wide; `>x` means the quantile is past the last bucket. Sample counts are the histogram counts.

## Results

Milliseconds. Dropped = iterations k6 could not start on time (the system was not keeping up). Peak CPU is `docker stats`, 100 = one core.

| Rate (/s) | Run | Samples (API / risk) | API p50 | p95 | p99 | p99.9 | Risk p50 | p95 | p99 | p99.9 | Dropped | Peak CPU % (top 3) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 10 | 1 | 757 / 757 | 33 | 69 | 91 | 129 | 7 | 15 | 24 | 38 | 0 | kafka 216, postgres 131, orchestrator 65 |
| 10 | 2 | 757 / 1239 | 48 | 83 | 109 | 162 | 11 | 18 | 26 | 66 | 0 | kafka 207, postgres 182, orchestrator 105 |
| 10 | 3 | 757 / 1532 | 52 | 108 | 275 | 414 | 12 | 23 | 48 | 199 | 0 | kafka 216, postgres 170, orchestrator 96 |
| 25 | 1 | 1868 / 1556 | 39 | 84 | 162 | 549 | 9 | 19 | 86 | 198 | 4 | kafka 228, postgres 167, orchestrator 162 |
| 25 | 2 | 1859 / 892 | 63 | 266 | 445 | 839 | 16 | 63 | 252 | 475 | 2 | kafka 216, postgres 187, orchestrator 121 |
| 25 | 3 | 1872 / 921 | 49 | 164 | 360 | 1477 | 12 | 24 | 95 | >1.0 | 1 | kafka 225, postgres 169, orchestrator 152 |
| 50 | 1 | 3720 / 3716 | 49 | 108 | 158 | 366 | 12 | 25 | 40 | 127 | 0 | postgres 230, kafka 214, orchestrator 176 |
| 50 | 2 | 3728 / 880 | 67 | 274 | 409 | 591 | 24 | 114 | 950 | >1.0 | 5 | postgres 200, kafka 188, orchestrator 163 |
| 50 | 3 | 3664 / 12 | 42 | 236 | 564 | 910 | 393 | 900 | 980 | 998 | 68 | postgres 205, kafka 198, orchestrator 152 |
| 75 | 1 | 5096 / 1872 | 62 | 216 | 409 | 691 | 24 | 85 | 198 | 245 | 357 | kafka 238, postgres 230, orchestrator 205 |
| 75 | 2 | 5566 / 135 | 87 | 354 | 581 | 908 | 68 | 740 | 948 | 995 | 27 | postgres 210, orchestrator 180, kafka 172 |
| 75 | 3 | 5593 / 6 | 48 | 153 | 293 | 478 | 375 | 925 | 985 | 998 | 0 | postgres 227, orchestrator 175, kafka 168 |
| 100 | 1 | 7391 / 6 | 65 | 436 | 710 | 1351 | 500 | 950 | 990 | 999 | 50 | postgres 234, orchestrator 207, kafka 185 |
| 100 | 2 | 5918 / 8 | 1010 | 2864 | 4167 | 5661 | 750 | >1.0 | >1.0 | >1.0 | 335 | postgres 253, orchestrator 209, kafka 155 |
| 100 | 3 | 7262 / 6 | 95 | 468 | 856 | 1428 | 125 | 425 | 485 | 498 | 191 | postgres 266, kafka 229, orchestrator 190 |
| 150 | 1 | 7779 / 6 | 1124 | 3205 | 4967 | 6230 | 1000 | >1.0 | >1.0 | >1.0 | 307 | postgres 217, orchestrator 214, kafka 169 |
| 150 | 2 | 7621 / 5 | 1103 | 3411 | 5210 | 6476 | 917 | >1.0 | >1.0 | >1.0 | 341 | postgres 208, orchestrator 200, kafka 110 |
| 150 | 3 | 2460 / 32 | 1510 | 19603 | >30.0 | >30.0 | 895 | >1.0 | >1.0 | >1.0 | 4791 | postgres 200, kafka 193, orchestrator 147 |

| Rate (/s) | Run | Burst attempts from the 10th | Declined | Attempts 1-9 declined | Risk decisions (approve / step_up / review / decline) |
| --- | --- | --- | --- | --- | --- |
| 10 | 1 | 39 | 39 | 0 | 599 / 114 / 5 / 39 |
| 10 | 2 | 39 | 39 | 0 | 1042 / 147 / 10 / 39 |
| 10 | 3 | 39 | 39 | 0 | 1320 / 158 / 13 / 39 |
| 25 | 1 | 93 | 75 | 0 | 1252 / 222 / 7 / 75 |
| 25 | 2 | 90 | 35 | 0 | 728 / 119 / 10 / 35 |
| 25 | 3 | 93 | 45 | 0 | 741 / 131 / 4 / 45 |
| 50 | 1 | 180 | 179 | 0 | 2991 / 524 / 22 / 179 |
| 50 | 2 | 183 | 31 | 0 | 727 / 117 / 4 / 32 |
| 50 | 3 | 183 | 0 | 0 | 12 / 0 / 0 / 0 |
| 75 | 1 | 246 | 60 | 0 | 1571 / 231 / 7 / 63 |
| 75 | 2 | 273 | 0 | 0 | 119 / 16 / 0 / 0 |
| 75 | 3 | 273 | 0 | 0 | 6 / 0 / 0 / 0 |
| 100 | 1 | 360 | 0 | 0 | 6 / 0 / 0 / 0 |
| 100 | 2 | 303 | 0 | 0 | 7 / 1 / 0 / 0 |
| 100 | 3 | 363 | 0 | 0 | 6 / 0 / 0 / 0 |
| 150 | 1 | 426 | 0 | 0 | 6 / 0 / 0 / 0 |
| 150 | 2 | 423 | 0 | 0 | 4 / 1 / 0 / 0 |
| 150 | 3 | 57 | 0 | 0 | 32 / 0 / 0 / 0 |

A caveat on the risk columns: when the risk service is saturated or the circuit is open, the risk server span count no longer matches the API count (it holds the backlog of earlier runs finishing late, or only a few replies), so its percentiles for such runs describe that backlog, not the run's traffic. Read the risk server p99 only where its sample count is close to the API's.

### Throughput versus p99

Median over the three runs of the payment API p99 excluding PSP time:

| Rate (/s) | API p99 (ms) | What happened |
| --- | --- | --- |
| 10 | 109 | Within budget in two runs of three (91, 109 and 275 ms); risk p99 24 to 48 ms |
| 25 | 360 | Over budget; the risk server p99 jumped to 86, 252 and 95 ms |
| 50 | 409 | Run 1 held (158 ms API, 40 ms risk); in runs 2 and 3 the risk circuit opened |
| 75 | 409 | The risk circuit opened in every run; 357 iterations dropped in run 1 |
| 100 | 856 | Backlog; the API p50 reaches 1 s in one run |
| 150 | 5,000+ | Collapse: p50 above 1 s, one run dropped 4,791 of its arrivals |

Latency first bends between 10 and 25 payments/s, where the p95 starts to move (about 100 to 270 ms), and it breaks above 75/s.

### What saturated first

Postgres, the orchestrator and Kafka together, not a single container: from 25/s Postgres peaked at 167 to 266% CPU, the orchestrator at 120 to 215% and Kafka at 155 to 238%, on an 8-thread laptop that also runs k6 and the Docker VM. The risk service itself peaked at 11 to 86% of one core (and from 100/s it was mostly bypassed, circuit open), but it is a single uvicorn worker, so a stall in its event loop (the decision-log insert, a Redis call) shows up as a risk server p99 of 100 ms or more, and the orchestrator's 100 ms deadline then times the call out. Repeated timeouts open the circuit (ADR 0012), after which payments are decided by the fallback policy until it closes; that is why the risk decision count collapses from 50/s up. I did not isolate whether Postgres lock contention (the hot-account question of design doc section 13) or plain CPU contention is the first cause; T3's span and Postgres statement statistics would show it, and that is the next measurement to take.

## The card-testing scenario

Each burst is 12 attempts on one card, so attempts 10 to 12 are over the velocity limit (`VELOCITY_EXTREME` at 10 attempts on a payment method). At 10 payments/s, with the risk service answering, all 39 of 39 attempts past the threshold were declined in each of the three runs, and none of attempts 1 to 9 was declined, on top of the mixed genuine traffic. In the first 50/s run, 179 of 180 were declined. Where the risk service was slow or the circuit open, bursts were **not** declined (rows with few or 0 declined): the fallback policy does not count velocity (ADR 0012). So the scenario passes while the risk service answers within its deadline and fails exactly where the latency budget fails.

## Replay

After the three rounds, `python -m risk.replay` over the whole decision log (23,198 decisions, counted by hand with `SELECT count(*) FROM risk.decision` after the run, because the count query in `run.py` used the wrong schema and `decisions_in_log` in the JSON is empty; the log includes seeding and trial runs on this stack) exited 0: `0 mismatched decision(s)`. Rule set `rules-v3` evaluated on every logged snapshot gave the logged decision and reason codes.

## Gate

| Criterion | Result |
| --- | --- |
| Payment API p99 excluding PSP time under 250 ms at the chosen rate | **Not met.** Best case, 10/s: 91, 109, 275 ms |
| Risk server p99 under 50 ms | Run 1 at 10/s only (24 ms, clean sample count); runs 2 and 3 (26, 48 ms) have risk sample counts above the API's, so they are not clean evidence; not met at 25/s and above |
| Card-testing bursts declined after the threshold under load | Met at 10/s and in the first 50/s run; not where the risk service timed out |
| Replay over the whole decision log exits 0 | **Met** |

**The gate stays open.** Next, in the order I would try them: (1) rerun on the planned environment (a t4g.xlarge, k6 off-box), which removes the 1.9 GiB memory limit and the co-located load generator and shows whether the box or the design is the limit; (2) run the risk service with more than one worker, and give its decision-log insert and Redis call their own spans; (3) read T3's span and Postgres statement statistics for hot-account contention before changing anything; (4) the same-box comparison with the risk call bypassed (design doc rule 5).

## Reproducing

```
docker compose up -d --build --wait
python loadtest/run.py --steps 10,25,50,75,100,150 --runs 3 --duration 60 --warmup 60 --warmup-rate 25
python loadtest/report.py loadtest/results/<stamp>/report.json
```

This report's numbers are in [`loadtest/results/20261226T204548Z/report.json`](../loadtest/results/20261226T204548Z/report.json). Details in [`loadtest/README.md`](../loadtest/README.md).

Limitations: runs were not isolated (10 s between runs; a saturated run leaves a backlog for the next); a first seeding attempt at 40 concurrent payers timed the risk service out and was aborted, and its payments and decisions remain in the log (the stack was not reset); k6 ran on the same VM.
