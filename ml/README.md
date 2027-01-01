# Fraud model

Plumb's payer fraud model ([#169](https://github.com/stvijayanand/plumb/issues/169)). So far it builds the training set ([#172](https://github.com/stvijayanand/plumb/issues/172)).

```sh
uv run python -m fraud.training_set   # fetches the dataset into data/, then writes data/training-set.parquet
uv run python -m pytest               # needs Docker: the skew test runs the risk service
```

On an HTTPS-inspecting network, set `UV_NATIVE_TLS=1`. `data/` is never committed.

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

`tests/sparkov-sample.csv` is derived from the dataset: 130 transactions each of three payers, as digests.
