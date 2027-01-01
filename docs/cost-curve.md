<!-- Written by `uv run python -m fraud.cost_curve` (ml/). Do not edit. -->

# Cost curve and score thresholds

What each way of deciding would cost, and the score thresholds of rule set `rules-v4`
([#175](https://github.com/stvijayanand/plumb/issues/175)). The thresholds are chosen on the
validation period and reported on the test period. `rules-v4` with `fraud-v1`
is a **challenger**: it decides nothing live.

## Thresholds

| Proposes | Score at or above |
| --- | --- |
| step_up | 0.004 |
| review | 0.1 |
| decline | 0.97 |

They cost least on the validation period among those that review at most
2% of payments, rules' reviews included. Of equal ones, the highest.
The search tried 0.001 to 0.009 in steps of 0.001, then 0.01 to 0.99 in steps of 0.01.

## Cost curve

Validation period. Each panel moves one threshold and holds the others as chosen, and has its
own cost scale. The thresholds stay in order (step up, review, decline), so each curve ends where
it meets its neighbour. The [numbers](cost-curve.json) hold each point's review rate: a point
cheaper than the chosen one reviews more than the cap.

![Expected cost at each threshold, with the chosen thresholds marked](cost-curve.svg)

## How cost is counted

The design doc's formula (section 14), with terms for a step-up:

| Decision | Fraud | Genuine |
| --- | --- | --- |
| approve | amount + chargeback fee | nothing |
| step_up | the same, times the share a step-up fails to stop | lost margin, times the share lost |
| review | one review | one review |
| decline | nothing | lost margin |

Parameters, `cost-v1` ([file](../ml/src/fraud/cost-v1.json)):

| Parameter | Value |
| --- | --- |
| `version` | cost-v1 |
| `chargeback_fee_cents` | 1500 |
| `lost_margin_rate` | 0.1 |
| `review_cents` | 400 |
| `step_up_genuine_loss_rate` | 0.05 |
| `step_up_fraud_stop_rate` | 0.9 |
| `review_rate_cap` | 0.02 |

**Fraud caught** and **false positives** are expectations: a step-up stops only part of the
fraud it meets and loses only part of the genuine payers, and a review is taken to end in the
right answer. **Genuine not approved** counts every genuine payment stepped up, reviewed or
declined. Amounts are the payments' own.

## Test period

555,556 payments, 1,982 of them fraud, $1,025,425.

|  | Fraud caught | Fraud caught, $ | False positives | False positives, $ | Genuine not approved | Genuine not approved, $ | Review rate | Cost |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| Champion rules alone (`rules-v3`) | 1,351 | $973,632 | 1 | $57 | 26,981 | $10,027,074 | 5.10% | $174,506 |
| Challenger rules alone (`rules-v4`) | 981 | $841,583 | 1 | $57 | 6,883 | $5,322,562 | 1.41% | $230,232 |
| Model alone (`fraud-v1`) | 1,833 | $1,003,351 | 824 | $216,179 | 17,606 | $4,836,124 | 0.37% | $54,190 |
| Both (the challenger) | 1,850 | $1,015,725 | 656 | $98,801 | 20,490 | $7,255,413 | 1.51% | $55,211 |

The model alone is read with the same thresholds, which were chosen for rules and model together,
not for it.

**At these thresholds the model alone costs $1,021 less than rules and model together.** It is not a choice open to us: rules stay, as the guaranteed hard block and the decision when there is no model ([ADR 0011](adr/0011-rules-first-most-restrictive-wins.md)).

By decision:

|  | Decision | Fraud | Fraud, $ | Genuine | Genuine, $ |
| --- | --- | --- | --- | --- | --- |
| `rules-v3` | approve | 631 | $51,791 | 526,593 | $27,402,505 |
| `rules-v3` | step_up | 1 | $19 | 21 | $1,148 |
| `rules-v3` | review | 1,350 | $973,614 | 26,960 | $10,025,926 |
| `rules-v3` | decline | 0 | $0 | 0 | $0 |
| `rules-v4` | approve | 1,001 | $183,840 | 546,691 | $32,107,016 |
| `rules-v4` | step_up | 1 | $19 | 21 | $1,148 |
| `rules-v4` | review | 980 | $841,566 | 6,862 | $5,321,414 |
| `rules-v4` | decline | 0 | $0 | 0 | $0 |
| `fraud-v1` | approve | 118 | $12,027 | 535,968 | $32,593,455 |
| `fraud-v1` | step_up | 307 | $100,464 | 16,284 | $4,150,945 |
| `fraud-v1` | review | 755 | $362,622 | 1,312 | $676,547 |
| `fraud-v1` | decline | 802 | $550,313 | 10 | $8,632 |
| `rules-v4+fraud-v1` | approve | 110 | $6,237 | 533,084 | $30,174,166 |
| `rules-v4+fraud-v1` | step_up | 219 | $34,630 | 12,918 | $1,803,390 |
| `rules-v4+fraud-v1` | review | 851 | $434,246 | 7,562 | $5,443,391 |
| `rules-v4+fraud-v1` | decline | 802 | $550,313 | 10 | $8,632 |

## Validation period

Where the thresholds were chosen, so these flatter them.

271,658 payments, 1,433 of them fraud, $748,316.

|  | Fraud caught | Fraud caught, $ | False positives | False positives, $ | Genuine not approved | Genuine not approved, $ | Review rate | Cost |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| Champion rules alone (`rules-v3`) | 990 | $710,174 | 0 | $9 | 13,125 | $4,894,549 | 5.19% | $101,233 |
| Challenger rules alone (`rules-v4`) | 708 | $605,215 | 0 | $9 | 3,403 | $2,619,112 | 1.51% | $170,405 |
| Model alone (`fraud-v1`) | 1,355 | $738,944 | 457 | $115,575 | 9,885 | $2,691,645 | 0.51% | $27,622 |
| Both (the challenger) | 1,363 | $744,110 | 365 | $50,603 | 11,052 | $3,652,240 | 1.63% | $28,085 |

## Sensitivity

Each parameter changed alone, on the test period. The challenger is costed with the published
thresholds, and with thresholds chosen again on validation under the changed value. A cap below
the share the rules review alone can only be met by declining what they would review.

| Parameter | Value | Champion | Challenger, published thresholds | Re-chosen thresholds (step up / review / decline) | Challenger, re-chosen |
| --- | --- | --- | --- | --- | --- |
| `chargeback_fee_cents` | 0 | $165,039 | $53,232 | 0.007 / 0.14 / 0.97 | $52,490 |
| `chargeback_fee_cents` | 5000 | $196,594 | $59,827 | 0.004 / 0.1 / 0.97 | $59,827 |
| `lost_margin_rate` | 0.05 | $174,503 | $50,270 | 0.004 / 0.14 / 0.93 | $50,115 |
| `lost_margin_rate` | 0.25 | $174,514 | $70,031 | 0.009 / 0.08 / 0.99 | $63,915 |
| `review_cents` | 200 | $117,886 | $38,385 | 0.004 / 0.05 / 0.97 | $38,060 |
| `review_cents` | 1000 | $344,366 | $105,689 | 0.004 / 0.48 / 0.76 | $101,830 |
| `step_up_genuine_loss_rate` | 0.02 | $174,502 | $49,800 | 0.004 / 0.14 / 0.97 | $49,527 |
| `step_up_genuine_loss_rate` | 0.15 | $174,517 | $73,244 | 0.009 / 0.05 / 0.97 | $66,009 |
| `step_up_fraud_stop_rate` | 0.7 | $174,512 | $62,793 | 0.007 / 0.05 / 0.97 | $60,965 |
| `step_up_fraud_stop_rate` | 0.99 | $174,502 | $51,798 | 0.004 / 0.97 / 0.97 | $48,744 |
| `review_rate_cap` | 0.01 | $174,506 | $55,211 (over the cap) | 0.004 / 0.04 / 0.04 | $193,670 |
| `review_rate_cap` | 0.03 | $174,506 | $55,211 | 0.004 / 0.1 / 0.97 | $55,211 |

## What these numbers are not

- **The data is synthetic** (Sparkov, [`ml/`](../ml/README.md)), with one merchant, cards only
  and no countries, so the geography rule never fires. Real payments would give other numbers.
- **A review is assumed always right.** Real analysts miss fraud and decline genuine payers.
- **Validation also chose the model** (its parameters and when training stopped), so its
  scores there are a little better than on new data.
- **`rules-v4` reviews an amount over 10 times the payer's median, `rules-v3`
  over 5 times.** At 5 times the rules alone reviewed more than the cap, and a score can only
  tighten a rule, so no thresholds could have met it. Compare the two rules-alone rows for what
  that change gives up when the model is not there to make it up.
