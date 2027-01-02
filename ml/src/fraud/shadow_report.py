"""The shadow-vs-live report (#177), from the decisions a replay saved (fraud.replay_harness,
which writes it too): `uv run python -m fraud.shadow_report`. Writes docs/shadow-vs-live-phase4.md
and its numbers (.json). Run it on the machine that ran the replay: it names the machine.

The dataset's label for a payment is taken to be known 60 days after it was decided, on the
replay's clock, and the comparison is made when the replayed period ends. So only payments at
least that old are costed."""

import argparse
import json
import os
import platform
from collections.abc import Sequence
from dataclasses import asdict, replace
from datetime import timedelta
from pathlib import Path

import numpy as np

from fraud import cost
from fraud.cost_curve import BOTH, CHAMPION, DOCS, MODEL, RULES, SENSITIVITY
from fraud.decided import Decided, load
from fraud.markdown import count, table, usd
from fraud.training_set import DATA

NAME = "shadow-vs-live-phase4"
LABEL_MATURITY = timedelta(days=60)
SCORING_P99_LIMIT_MS = 20
SIDES = ("champion", "challenger")


def summarise(decided: Sequence[Decided], p: cost.Parameters) -> dict:
    if not decided:
        raise ValueError("no payment was replayed")
    first, last = min(d.decided_at for d in decided), max(d.decided_at for d in decided)
    mature = np.array([d.decided_at <= last - LABEL_MATURITY for d in decided])
    if not mature.any():
        raise ValueError(f"no payment is {LABEL_MATURITY.days} days old: nothing to compare")
    amount = np.array([d.amount_cents for d in decided], np.int64)
    fraud = np.array([d.is_fraud for d in decided], bool)
    codes = {side: cost.codes([getattr(d, side) for d in decided]) for side in SIDES}
    each_cost = {side: cost.costs(p, codes[side], amount, fraud) for side in SIDES}
    reports = {
        side: cost.report(p, codes[side][mature], amount[mature], fraud[mature]) for side in SIDES
    }
    review = cost.ACTIONS.index("review")
    rates = {
        side: {
            "all": float(np.mean(codes[side] == review)),
            "mature": reports[side]["review_rate"],
        }
        for side in SIDES
    }
    scoring = np.array([d.scoring_ms for d in decided])
    latency = {f"p{q}": float(np.percentile(scoring, q)) for q in (50, 95, 99)}
    latency["max"] = float(scoring.max())

    disagreements = []
    for champion, champion_action in enumerate(cost.ACTIONS):
        for challenger, challenger_action in enumerate(cost.ACTIONS):
            cell = (codes["champion"] == champion) & (codes["challenger"] == challenger)
            if champion == challenger or not cell.any():
                continue
            compared = cell & mature
            disagreements.append(
                {
                    "champion": champion_action,
                    "challenger": challenger_action,
                    "payments": int(cell.sum()),
                    "mature": int(compared.sum()),
                    "fraud": int(fraud[compared].sum()),
                    **_cents(each_cost, compared),
                }
            )

    def costs_under(varied: cost.Parameters) -> dict:
        return _cents(
            {side: cost.costs(varied, codes[side], amount, fraud) for side in SIDES}, mature
        )

    go_live = {
        "cheaper": reports["challenger"]["cost_cents"] < reports["champion"]["cost_cents"],
        "reviews": rates["challenger"]["mature"] <= p.review_rate_cap,
        "latency": latency["p99"] < SCORING_P99_LIMIT_MS,
    }
    return {
        "parameters": asdict(p),
        "champion": CHAMPION,
        "challenger": BOTH,
        "period": {
            "from": first.isoformat(),
            "to": last.isoformat(),
            "mature_to": (last - LABEL_MATURITY).isoformat(),
        },
        "payments": {
            "all": len(decided),
            "mature": int(mature.sum()),
            "mature_fraud": int(fraud[mature].sum()),
        },
        "cost": reports,
        "review_rate": rates,
        "disagreements": disagreements,
        "scoring_ms": latency,
        "machine": f"{platform.system()} {platform.machine()}, {os.cpu_count()} logical CPUs",
        "go_live": go_live | {"go": all(go_live.values())},
        # The review cap is not a cost: its sensitivity is the review rate, above.
        "sensitivity": [
            {"parameter": name, "value": value, **costs_under(replace(p, **{name: value}))}
            for name, values in SENSITIVITY.items()
            if name != "review_rate_cap"
            for value in values
        ],
    }


def _cents(each_cost: dict, which: np.ndarray) -> dict:
    """What each side's decisions on those payments cost."""
    return {f"{side}_cents": float(each_cost[side][which].sum()) for side in SIDES}


def publish(results: dict, directory: Path = DOCS) -> None:
    directory.mkdir(parents=True, exist_ok=True)
    (directory / f"{NAME}.json").write_text(
        json.dumps(results, indent=2) + "\n", encoding="utf-8", newline="\n"
    )
    (directory / f"{NAME}.md").write_text(_page(results), encoding="utf-8", newline="\n")


def _verdict(results: dict) -> str:
    saved = results["cost"]["champion"]["cost_cents"] - results["cost"]["challenger"]["cost_cents"]
    difference = f"{usd(abs(saved))} {'less' if saved >= 0 else 'more'}"
    if results["go_live"]["go"]:
        head = (
            f"**Go.** The challenger passes all three parts of the go-live test: it cost"
            f" {difference} than the champion on mature labels. Passing makes promotion"
            " *possible*. Switching the champion is a person's decision, and nothing here does it."
        )
    else:
        head = (
            "**No-go.** The challenger fails the go-live test below. It cost"
            f" {difference} than the champion on mature labels. The champion stays."
        )
    return head


def _tests(results: dict) -> str:
    passed = results["go_live"]
    cap = results["parameters"]["review_rate_cap"]
    rows = [
        [
            "Costs less than the champion on mature labels",
            f"{usd(results['cost']['challenger']['cost_cents'])} against"
            f" {usd(results['cost']['champion']['cost_cents'])}",
            passed["cheaper"],
        ],
        [
            f"Review rate at or under {cap:.0%}",
            f"{results['review_rate']['challenger']['mature']:.2%}",
            passed["reviews"],
        ],
        [
            f"Scoring p99 under {SCORING_P99_LIMIT_MS} ms",
            f"{results['scoring_ms']['p99']:.1f} ms",
            passed["latency"],
        ],
    ]
    return table(
        ["Test", "Challenger", "Passes"],
        [[test, value, "yes" if ok else "no"] for test, value, ok in rows],
    )


def _comparison(results: dict) -> str:
    rows = []
    for side in SIDES:
        r = results["cost"][side]
        rows.append(
            [
                f"{side.title()} (`{results[side]}`)",
                count(r["fraud_caught"]["count"]),
                usd(r["fraud_caught"]["cents"]),
                count(r["false_positives"]["count"]),
                usd(r["false_positives"]["cents"]),
                count(r["genuine_not_approved"]["count"]),
                f"{results['review_rate'][side]['mature']:.2%}",
                f"{results['review_rate'][side]['all']:.2%}",
                usd(r["cost_cents"]),
            ]
        )
    return table(
        [
            "",
            "Fraud caught",
            "Fraud caught, $",
            "False positives",
            "False positives, $",
            "Genuine not approved",
            "Review rate",
            "Review rate, every payment",
            "Cost",
        ],
        rows,
    )


def _disagreements(results: dict) -> str:
    return table(
        [
            "Champion",
            "Challenger",
            "Payments",
            "With mature labels",
            "of them fraud",
            "Champion's cost",
            "Challenger's cost",
        ],
        [
            [
                d["champion"],
                d["challenger"],
                count(d["payments"]),
                count(d["mature"]),
                count(d["fraud"]),
                usd(d["champion_cents"]),
                usd(d["challenger_cents"]),
            ]
            for d in results["disagreements"]
        ],
    )


def _latency(latency: dict) -> str:
    return table(list(latency), [[f"{value:.1f} ms" for value in latency.values()]])


def _page(results: dict) -> str:
    p = results["parameters"]
    period = results["period"]
    payments = results["payments"]
    latency = results["scoring_ms"]
    differ = sum(d["payments"] for d in results["disagreements"])
    sensitivity = table(
        ["Parameter", "Value", "Champion", "Challenger"],
        [
            [
                f"`{row['parameter']}`",
                str(row["value"]),
                usd(row["champion_cents"]),
                usd(row["challenger_cents"]),
            ]
            for row in results["sensitivity"]
        ],
    )
    return f"""<!-- Written by `uv run python -m fraud.replay_harness` (ml/). Do not edit. -->

# Shadow vs live: `{results["challenger"]}` against `{results["champion"]}`

The Phase 4 shadow report ([#177](https://github.com/stvijayanand/plumb/issues/177)). The
held-out period of the [Sparkov data](../ml/README.md) was run through the risk service, its
outbox relay and its shadow scorer. The champion decided each payment; the challenger decided
it again from the logged feature snapshot, enforcing nothing.

## Verdict

{_verdict(results)}

{_tests(results)}

The test is [#169](https://github.com/stvijayanand/plumb/issues/169)'s.

## What was compared

- **{count(payments["all"])} payments**, from {period["from"][:10]} to {period["to"][:10]}, on
  the dataset's clock.
- **{count(payments["mature"])} with mature labels**, {count(payments["mature_fraud"])} of them
  fraud. A label is taken to arrive {LABEL_MATURITY.days} days after the decision, and the
  comparison is made when the period ends, so it covers payments up to
  {period["mature_to"][:10]}. Costs and the first review rate use these only, and so do
  the go-live test's cost and review parts. Later payments count towards the disagreements, the
  second review rate and the scoring latency, the test's third part.

## Cost on mature labels

{_comparison(results)}

Costs are expected costs under `{p["version"]}` ([parameters](cost-curve.md#how-cost-is-counted)):
a step-up stops only part of the fraud it meets, and a review is taken to end in the right
answer.

## Where they disagree

They decided {count(differ)} of {count(payments["all"])} payments differently
({differ / payments["all"]:.2%}). Where they agree they cost the same.

{_disagreements(results)}

## Scoring latency

{_latency(latency)}

The shadow scorer's own measure of the challenger's rules, score and contributions, over every
payment, without the database. One scorer ran, as in the Compose stack. Measured on
{results["machine"]}, which was also running the decision service, Postgres, Redis,
Kafka and the load itself. It is not the ARM demo machine, and it is not the latency of a live
decision with a model ([#176](https://github.com/stvijayanand/plumb/issues/176)).

## Sensitivity

Each cost parameter changed alone, on mature labels. The decisions are the logged ones: the
thresholds are not chosen again ([the cost curve](cost-curve.md#sensitivity) does that).

{sensitivity}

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
- **`{RULES}` is not `{CHAMPION}` with a score added.** It also reviews an amount over 10 times
  the payer's median instead of 5, so the difference is the rules change and `{MODEL}` together.
"""


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--decisions", type=Path, default=DATA / "replay.parquet")
    parser.add_argument("--out", type=Path, default=DOCS)
    args = parser.parse_args(argv)

    results = summarise(load(args.decisions), cost.load())
    publish(results, args.out)
    for side in SIDES:
        report = results["cost"][side]
        print(f"{results[side]:<20}{usd(report['cost_cents']):>12}")
    print(f"scoring p99 {results['scoring_ms']['p99']:.1f} ms")
    print("go" if results["go_live"]["go"] else "no-go", results["go_live"])


if __name__ == "__main__":
    main()
