<!-- Written by `uv run python -m fraud.replay_harness` (ml/). Do not edit. -->

# Shadow vs live: `rules-v4+fraud-v1` against `rules-v3`

The Phase 4 shadow report ([#177](https://github.com/stvijayanand/plumb/issues/177)). The
held-out period of the [Sparkov data](../ml/README.md) was run through the risk service, its
outbox relay and its shadow scorer. The champion decided each payment; the challenger decided
it again from the logged feature snapshot, enforcing nothing.

## Verdict

**Go.** The challenger passes all three parts of the go-live test: it cost $78,171 less than the champion on mature labels. Passing makes promotion *possible*. Switching the champion is a person's decision, and nothing here does it.

| Test | Challenger | Passes |
| --- | --- | --- |
| Costs less than the champion on mature labels | $36,377 against $114,547 | yes |
| Review rate at or under 2% | 1.55% | yes |
| Scoring p99 under 20 ms | 7.7 ms | yes |

The test is [#169](https://github.com/stvijayanand/plumb/issues/169)'s.

## What was compared

- **555,556 payments**, from 2020-06-21 to 2020-12-31, on
  the dataset's clock.
- **346,123 with mature labels**, 1,470 of them
  fraud. A label is taken to arrive 60 days after the decision, and the
  comparison is made when the period ends, so it covers payments up to
  2020-11-01. Costs and the first review rate use these only, and so do
  the go-live test's cost and review parts. Later payments count towards the disagreements, the
  second review rate and the scoring latency, the test's third part.

## Cost on mature labels

|  | Fraud caught | Fraud caught, $ | False positives | False positives, $ | Genuine not approved | Review rate | Review rate, every payment | Cost |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| Champion (`rules-v3`) | 1,005 | $720,063 | 0 | $24 | 16,726 | 5.12% | 5.10% | $114,547 |
| Challenger (`rules-v4+fraud-v1`) | 1,375 | $749,908 | 436 | $66,838 | 13,342 | 1.55% | 1.51% | $36,377 |

Costs are expected costs under `cost-v1` ([parameters](cost-curve.md#how-cost-is-counted)):
a step-up stops only part of the fraud it meets, and a review is taken to end in the right
answer.

## Where they disagree

They decided 30,490 of 555,556 payments differently
(5.49%). Where they agree they cost the same.

| Champion | Challenger | Payments | With mature labels | of them fraud | Champion's cost | Challenger's cost |
| --- | --- | --- | --- | --- | --- | --- |
| approve | step_up | 9,106 | 6,071 | 95 | $8,731 | $2,400 |
| approve | review | 682 | 493 | 205 | $18,330 | $1,972 |
| approve | decline | 121 | 89 | 88 | $12,264 | $33 |
| step_up | review | 1 | 1 | 1 | $3 | $4 |
| review | approve | 15,879 | 9,652 | 3 | $38,608 | $1,174 |
| review | step_up | 4,010 | 2,673 | 58 | $10,692 | $6,355 |
| review | decline | 691 | 534 | 529 | $2,136 | $656 |

## Scoring latency

| p50 | p95 | p99 | max |
| --- | --- | --- | --- |
| 3.8 ms | 6.0 ms | 7.7 ms | 232.4 ms |

The shadow scorer's own measure of the challenger's rules, score and contributions, over every
payment, without the database. One scorer ran, as in the Compose stack. Measured on
Windows AMD64, 8 logical CPUs, which was also running the decision service, Postgres, Redis,
Kafka and the load itself. It is not the ARM demo machine, and it is not the latency of a live
decision with a model ([#176](https://github.com/stvijayanand/plumb/issues/176)).

## Sensitivity

Each cost parameter changed alone, on mature labels. The decisions are the logged ones: the
thresholds are not chosen again ([the cost curve](cost-curve.md#sensitivity) does that).

| Parameter | Value | Champion | Challenger |
| --- | --- | --- | --- |
| `chargeback_fee_cents` | 0 | $107,571 | $34,947 |
| `chargeback_fee_cents` | 5000 | $130,826 | $39,712 |
| `lost_margin_rate` | 0.05 | $114,546 | $33,035 |
| `lost_margin_rate` | 0.25 | $114,551 | $46,402 |
| `review_cents` | 200 | $79,101 | $25,661 |
| `review_cents` | 1000 | $220,885 | $68,525 |
| `step_up_genuine_loss_rate` | 0.02 | $114,546 | $32,779 |
| `step_up_genuine_loss_rate` | 0.15 | $114,552 | $48,367 |
| `step_up_fraud_stop_rate` | 0.7 | $114,554 | $41,901 |
| `step_up_fraud_stop_rate` | 0.99 | $114,544 | $33,890 |

## Reproducing it

From `ml/`, with Docker running: `uv run python -m fraud.replay_harness`. It fetches and
checks the dataset, starts its own Postgres, Redis and Kafka, and takes some hours. The
decisions are the same each time; the latency figures depend on the machine.

## What these numbers are not

- **The data is synthetic.** Its fraud follows the simulator's rules, so the model looks better
  here than it would on real payments. A go here is no evidence about real fraud.
- **One merchant, cards only, no countries**, so the geography rule never fires, and no ACH.
- **No orchestrator took part.** Every payment was taken to go through and to join the payer's
  history, as in training, whatever was decided on it. A declined payment would not.
- **A review is assumed always right.** Real analysts miss fraud and decline genuine payers.
- **The cards that are only ever fraud are left out**, as in training
  ([why](../ml/README.md#what-is-left-out)).
- **`rules-v4` is not `rules-v3` with a score added.** It also reviews an amount over 10 times
  the payer's median instead of 5, so the difference is the rules change and `fraud-v1` together.
