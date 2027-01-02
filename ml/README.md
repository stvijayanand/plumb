# Fraud model

Plumb's payer fraud model ([#169](https://github.com/stvijayanand/plumb/issues/169)). It builds the training set ([#172](https://github.com/stvijayanand/plumb/issues/172)), trains the model and releases it to the risk service ([#173](https://github.com/stvijayanand/plumb/issues/173)), chooses its score thresholds from a cost curve ([#175](https://github.com/stvijayanand/plumb/issues/175)), and compares it in shadow with the live rules ([#177](https://github.com/stvijayanand/plumb/issues/177)). The [model card](../docs/model-card.md) sums it up.

```sh
uv run python -m fraud.training_set   # fetches the dataset into data/, then writes data/training-set.parquet
uv run python -m fraud.train          # trains, tracks the run in data/mlflow.db and prints its id and metrics
uv run python -m fraud.export RUN fraud-v2   # releases that run's model to the risk service
uv run python -m fraud.cost_curve     # chooses the score thresholds and writes docs/cost-curve.md
uv run python -m fraud.replay_harness # runs the test period through the service and writes the shadow-vs-live report (hours)
uv run mlflow ui --backend-store-uri sqlite:///data/mlflow.db   # browse the runs
uv run python -m pytest               # needs Docker: the skew and harness tests run the risk service
```

On an HTTPS-inspecting network, set `UV_NATIVE_TLS=1`. If Python dies with `no OPENSSL_Applink` on Windows, an antivirus has set `SSLKEYLOGFILE`: unset it. `data/` is never committed.

## Dataset

Sparkov, simulated card transactions from 2019-01-01 to 2020-12-31: [kartik2112/fraud-detection](https://www.kaggle.com/datasets/kartik2112/fraud-detection) on Kaggle, version 1. License: **CC0: Public Domain**, as its page states (checked 2026-12-31). The fetch refuses any other file:

| File | SHA-256 |
| --- | --- |
| `fraudTrain.csv` | `fd7139200dbfcbed0b6742bbe05a4f1abce532c4fef20918228a651647a3e75d` |
| `fraudTest.csv` | `12d553ab19440c752d2531ee1af44bb64f12cc3d3839f1649f19e81c230545f0` |

**It is synthetic.** Its fraud follows the simulator's rules, so a model will look better here than on real payments.

### How a transaction becomes a payment

- The cardholder is the payer and their card the payment method, both as digests.
- They all pay one merchant. Plumb keeps a payer's history within a merchant, and spread over the dataset's 693 merchants each history would be almost empty.
- Every transaction went through, so each one joins the payer's history after its own snapshot.
- The dataset's clock is read as UTC.

### What is left out

- **91 cards (904 transactions, 9.4% of the fraud) whose every transaction is fraud.** Every genuine cardholder is there from the start, so a payer first seen later is always one of these. A model would learn that a new payer is a fraudster, and flag every genuine new one.
- **The time of day.** Fraud is concentrated between 22:00 and 04:00 because the simulator puts it there, in the cardholder's local time, which Plumb doesn't know.
- **Merchant category, coordinates and personal columns.** A Plumb payment has no equivalent, or shouldn't.

## Features

`features-v1` is defined once, in [`risk.features`](../risk/src/risk/features.py), as a pure function of the feature snapshot. Training and scoring both call it. The snapshots are rebuilt here without Redis (`fraud.snapshots`), which could drift from the service, so `tests/test_skew.py` sends the same transactions through the running service and requires identical snapshots.

## Splits

By time, never at random:

| Split | From | Rows | Fraud |
| --- | --- | --- | --- |
| warmup (fills histories, not trained on) | 2019-01-01 | 52,489 | 470 |
| train | 2019-02-01 | 971,787 | 4,862 |
| validation | 2020-03-01 | 271,658 | 1,433 |
| test (the publisher's own test file) | 2020-06-21 12:14 | 555,556 | 1,982 |

Fraud is rarer in the test period (0.36%) than in training (0.50%), which the evaluation has to account for.

`src/fraud/sparkov-sample.csv` is derived from the dataset: 130 transactions each of three payers, as digests.

## Model

`fraud-v1` is a LightGBM model of 991 trees with 7 leaves each. It learned from the train period, and the validation period chose its parameters and when to stop. The same data and seed give the same model, byte for byte. Its parameters, data hash and metrics are in [its metadata](../risk/src/risk/models/fraud-v1.json).

| | Validation | Test | Test, ranking by amount alone |
| --- | --- | --- | --- |
| Precision-recall AUC | 0.832 | 0.785 | 0.124 |
| Fraud rate (the AUC of a random ranking) | 0.0053 | 0.0036 | 0.0036 |
| Recall, reviewing 0.5% of payments | 75.5% | 78.1% | 38.1% |
| Recall, reviewing 1% | 86.4% | 86.8% | 46.7% |
| Recall, reviewing 2% | 92.5% | 91.8% | 57.9% |

- **The data is synthetic**, so read these as a check that the pipeline works, not as what real payments would give.
- **The score is a probability.** In the test period the mean score is 0.0036, which is also the fraud rate. Classes are not reweighted, which would break this.
- **Why shallow trees.** The top three contributions take nearly all of the scoring time, and their cost grows with depth. On validation, 826 trees of 31 leaves did no better (0.832) and took about four times as long. One payment takes `fraud-v1` about 1 to 4 ms at p99 on a laptop, against #169's 20 ms limit; the ARM demo machine is not measured yet.

### Score thresholds

`fraud.cost_curve` costs each decision with the parameters in [`cost-v1.json`](src/fraud/cost-v1.json), chooses the step-up, review and decline thresholds on the validation period and publishes [the result](../docs/cost-curve.md). Rule set `rules-v4` holds the thresholds, and a test holds it to the published ones. It also raises the amount anomaly from 5 to 10 times the payer's median, without which the rules alone review more than the 2% cap. A released rule set never changes, so other thresholds are a new rule set version, and other parameter values a new parameter file.

### Shadow vs live

`fraud.replay_harness` runs the test period through the running risk service, its outbox relay and its shadow scorer, on the dataset's clock, against Postgres, Redis and Kafka of its own. Champion and challenger decide every payment; labels count 60 days after the decision. It writes [the report](../docs/shadow-vs-live-phase4.md) and keeps the decisions in `data/replay.parquet`, from which `uv run python -m fraud.shadow_report` writes the report again. `--scorers` adds shadow scorer processes: a shorter run, on a busier machine, so slower scoring.

### Releasing a model

`fraud.export` copies a run's model and metadata into [`risk.models`](../risk/src/risk/models), adds their fingerprint to the manifest there, and gives the risk service's tests the scores the model gave in training. A released version is never changed or exported again: a better model is the next version.
