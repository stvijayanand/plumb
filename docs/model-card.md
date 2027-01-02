# Model card: `fraud-v1`

Plumb's payer fraud model. It scores one payment attempt with the probability that it is fraud, and
gives the three features that moved the score most. It runs only in shadow mode: **no live decision
uses it.**

**The data it learned from and was measured on is synthetic.** Nothing here says how it would do on
real payments.

| | |
| --- | --- |
| Version | `fraud-v1`, frozen: a change is a new version |
| Type | LightGBM, binary, 991 trees of 7 leaves |
| Features | `features-v1`, 13 of them |
| Files | [model](../risk/src/risk/models/fraud-v1.txt), [metadata](../risk/src/risk/models/fraud-v1.json) (parameters, seed, data hashes, metrics) |
| Used with | rule set `rules-v4`, whose thresholds turn the score into a decision |

## Intended use

A second opinion beside the rules, at authorization time: rules and score each propose a decision
and the most restrictive wins ([ADR 0011](adr/0011-rules-first-most-restrictive-wins.md)). The score
can tighten a decision, never loosen one. It is not for merchant risk, which is rules only, and not
for judging a payer beyond the attempt in hand.

## Data

Sparkov, simulated card transactions from 2019-01-01 to 2020-12-31:
[kartik2112/fraud-detection](https://www.kaggle.com/datasets/kartik2112/fraud-detection) on Kaggle,
version 1. **License: CC0: Public Domain**, as its page states (checked 2026-12-31). The file hashes
are in [`ml/README.md`](../ml/README.md#dataset).

Each cardholder is a payer, all paying one merchant. The split is by time: train from 2019-02-01,
validation from 2020-03-01, test from 2020-06-21.

## Features

All are computed from the feature snapshot by [`risk.features`](../risk/src/risk/features.py), which
training and scoring both call.

| Feature | What it is |
| --- | --- |
| `amount` | the attempt's amount |
| `attempts_10m`, `attempts_1h`, `attempts_24h`, `attempts_7d` | the payer's attempts in each window, this one included; counting stops at 200 |
| `amount_1h`, `amount_24h`, `amount_7d` | what those attempts add up to |
| `seconds_since_previous_attempt` | time since the payer's last attempt; unknown if that was over 7 days ago |
| `payments_known` | how many of the payer's payments went through (up to the last 50) |
| `median_payment` | their median |
| `amount_to_median`, `amount_to_largest` | this amount against the median and the largest |

Not used: merchant category, coordinates and personal columns (name, sex, date of birth, job,
address), which a Plumb payment has no equivalent of or shouldn't; the time of day, which the
simulator sets in the payer's local time that Plumb doesn't know; payment method, geography and
distinct-method signals, which this data can't teach.

## Evaluation

| | Validation | Test | Test, ranking by amount alone |
| --- | --- | --- | --- |
| Precision-recall AUC | 0.832 | 0.785 | 0.124 |
| Fraud rate (the AUC of a random ranking) | 0.0053 | 0.0036 | 0.0036 |
| Recall, reviewing 0.5% of payments | 75.5% | 78.1% | 38.1% |
| Recall, reviewing 1% | 86.4% | 86.8% | 46.7% |
| Recall, reviewing 2% | 92.5% | 91.8% | 57.9% |

Validation also chose the model's parameters and when training stopped, so its column flatters it.
The score is a probability: in the test period its mean is 0.0036, which is also the fraud rate.

## Cost curve

The thresholds of `rules-v4` are the ones that cost least on the validation period while reviewing
at most 2% of payments: step up at 0.004, review at 0.1, decline at 0.97.

![Expected cost at each threshold, with the chosen thresholds marked](cost-curve.svg)

[The full page](cost-curve.md) has the cost parameters, the test period's results and the
sensitivity to each parameter.

## Shadow comparison

[Shadow vs live](shadow-vs-live-phase4.md) has the challenger (`rules-v4` with this model) against
the champion (`rules-v3`) on the held-out period run through the service, and the go or no-go.

## Known biases and limits

- **Synthetic fraud follows the simulator's rules.** A model learns those rules, and looks better
  than it would on people trying not to be caught.
- **Cards that are only ever fraud are left out**: 91 cards, 904 transactions, 9.4% of the dataset's
  fraud. Every genuine payer is there from the start, so keeping them would teach that a new
  payer is a fraudster. No figure here says how well the model catches fraud on a new card.
- **Rule-decline selection bias.** In Plumb, a payment the rules decline never goes through, so it
  gets no label. This training data has no such gap, because nothing decided it, but any model
  retrained on Plumb's own traffic will learn only from what the rules let through.
- **Fallback outcomes are excluded.** An attempt decided by the fallback policy had no risk decision
  ([ADR 0012](adr/0012-risk-fallback-by-payment-group.md)). Training and the cost curve have none;
  training on Plumb's own labels must leave the flagged ones out too.
- **Fraud became rarer over time**: 0.50% of the training period, 0.36% of the test period.
- **One merchant, cards only, one card for each payer.** Nothing here covers ACH, a payer with
  several payment methods, or how merchants differ.
- **Fairness is not measured.** No personal column is a feature, but results were not compared across
  groups of payers, and amounts and frequency can stand in for things that differ between them.
