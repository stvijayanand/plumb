"""Chooses the fraud score's thresholds and publishes the cost curve (#175):
`uv run python -m fraud.cost_curve`, after fraud.training_set has fetched the dataset.

Every payment of the validation and test periods gets the snapshot the risk service would
log, the rules' decision on it and the released model's score. The validation period chooses
the thresholds, and the test period says what they give. Writes docs/cost-curve.md, its chart
(.svg) and its numbers (.json)."""

import argparse
import itertools
import json
from collections.abc import Sequence
from concurrent.futures import ProcessPoolExecutor
from dataclasses import asdict, dataclass, replace
from operator import attrgetter
from pathlib import Path

import matplotlib
import numpy as np
from matplotlib.figure import Figure
from matplotlib.ticker import FixedLocator, FuncFormatter, NullLocator
from risk import challenger, features, models, rule_sets

from fraud import cost, snapshots, sparkov
from fraud.sparkov import Transaction
from fraud.training_set import DATA, split_of

DOCS = Path(__file__).resolve().parents[3] / "docs"
CHAMPION = "rules-v3"
RULES = "rules-v4"  # the challenger's
MODEL = "fraud-v1"
BOTH = challenger.name(RULES, MODEL)
GRID = tuple(i / 1000 for i in range(1, 10)) + tuple(i / 100 for i in range(1, 100))
PERIODS = ("validation", "test")
# Each parameter, lower and higher than in cost-v1.
SENSITIVITY = {
    "chargeback_fee_cents": (0, 5_000),
    "lost_margin_rate": (0.05, 0.25),
    "review_cents": (200, 1_000),
    "step_up_genuine_loss_rate": (0.02, 0.15),
    "step_up_fraud_stop_rate": (0.70, 0.99),
    "review_rate_cap": (0.01, 0.03),
}


@dataclass(frozen=True)
class Period:
    """One split's payments, a value for each in every array."""

    rules: dict[str, np.ndarray]  # rule set -> its decision's code
    score: np.ndarray
    amount: np.ndarray  # cents
    fraud: np.ndarray


def score(transactions: Sequence[Transaction], workers: int = 1) -> dict[str, Period]:
    """The validation and test periods. The transactions come grouped by payer, each payer's
    in time order, and from the start: the earlier ones are the payers' histories."""
    payers = [list(g) for _, g in itertools.groupby(transactions, attrgetter("payer"))]
    if workers == 1:
        parts = list(map(_of_payer, payers))
    else:
        with ProcessPoolExecutor(workers) as pool:
            parts = list(pool.map(_of_payer, payers, chunksize=8))
    rows = [row for part in parts for row in part]
    model = models.load(MODEL)
    periods = {}
    for period in PERIODS:
        splits = [row for row in rows if row[0] == period]
        _, champion, tried, values, amounts, fraud = zip(*splits, strict=True)
        periods[period] = Period(
            {CHAMPION: cost.codes(champion), RULES: cost.codes(tried)},
            model.predict(np.array(values)),
            np.array(amounts, np.int64),
            np.array(fraud, bool),
        )
    return periods


def _of_payer(transactions: list[Transaction]) -> list[tuple]:
    rows = []
    for t, snapshot in zip(transactions, snapshots.of_payer(transactions), strict=True):
        period = split_of(t.at_ms)
        if period in PERIODS:
            rows.append(
                (
                    period,
                    rule_sets.evaluate(CHAMPION, snapshot).decision,
                    rule_sets.evaluate(RULES, snapshot).decision,
                    list(features.features(snapshot).values()),
                    t.amount_cents,
                    t.is_fraud,
                )
            )
    return rows


def _choose(p: cost.Parameters, period: Period) -> dict[str, float]:
    return cost.choose(p, period.rules[RULES], period.score, period.amount, period.fraud, GRID)


def _reports(p: cost.Parameters, period: Period, thresholds: dict) -> dict[str, dict]:
    """The champion, the challenger's rules alone, the model alone and the two together."""
    nothing = np.zeros(len(period.score), np.int8)
    decisions = {
        CHAMPION: period.rules[CHAMPION],
        RULES: period.rules[RULES],
        MODEL: cost.decide(nothing, period.score, thresholds),
        BOTH: cost.decide(period.rules[RULES], period.score, thresholds),
    }
    return {k: cost.report(p, d, period.amount, period.fraud) for k, d in decisions.items()}


def _curve(p: cost.Parameters, period: Period, thresholds: dict, action: str) -> list:
    """[threshold, cost in cents] as `action`'s threshold moves, the others as chosen. The
    thresholds stay in order: step_up <= review <= decline."""
    order = cost.THRESHOLD_ACTIONS
    i = order.index(action)
    low = max((thresholds[a] for a in order[:i] if a in thresholds), default=0.0)
    high = min((thresholds[a] for a in order[i + 1 :] if a in thresholds), default=1.0)
    points = []
    for t in (t for t in GRID if low <= t <= high):
        decided = cost.decide(period.rules[RULES], period.score, thresholds | {action: t})
        review_rate = float(np.mean(decided == cost.ACTIONS.index("review")))
        total = cost.costs(p, decided, period.amount, period.fraud).sum()
        points.append([t, float(total), review_rate])
    return points


def _sensitivity(p: cost.Parameters, periods: dict, thresholds: dict) -> list[dict]:
    rows = []
    for name, values in SENSITIVITY.items():
        for value in values:
            varied = replace(p, **{name: value})
            test = _reports(varied, periods["test"], thresholds)
            row = {
                "parameter": name,
                "value": value,
                "champion_cents": test[CHAMPION]["cost_cents"],
                "published_cents": test[BOTH]["cost_cents"],
                "published_over_cap": test[BOTH]["review_rate"] > varied.review_rate_cap,
                "thresholds": None,
                "rechosen_cents": None,
            }
            try:
                row["thresholds"] = _choose(varied, periods["validation"])
            except cost.OverReviewCap:
                pass
            else:
                again = _reports(varied, periods["test"], row["thresholds"])
                row["rechosen_cents"] = again[BOTH]["cost_cents"]
            rows.append(row)
    return rows


def run(transactions: Sequence[Transaction], parameters: cost.Parameters, workers: int = 1) -> dict:
    periods = score(transactions, workers)
    validation = periods["validation"]
    thresholds = _choose(parameters, validation)
    return {
        "parameters": asdict(parameters),
        "champion": CHAMPION,
        "rules": RULES,
        "model": MODEL,
        "thresholds": thresholds,
        "payments": {name: len(period.score) for name, period in periods.items()},
        **{name: _reports(parameters, period, thresholds) for name, period in periods.items()},
        "curves": {a: _curve(parameters, validation, thresholds, a) for a in thresholds},
        "sensitivity": _sensitivity(parameters, periods, thresholds),
    }


def publish(results: dict, directory: Path = DOCS) -> None:
    directory.mkdir(parents=True, exist_ok=True)
    (directory / "cost-curve.json").write_text(
        json.dumps(results, indent=2) + "\n", encoding="utf-8", newline="\n"
    )
    (directory / "cost-curve.md").write_text(_page(results), encoding="utf-8", newline="\n")
    _chart(results, directory / "cost-curve.svg")


SURFACE, INK, MUTED, GRIDLINE, SERIES = "#fcfcfb", "#0b0b0b", "#52514e", "#e4e3df", "#2a78d6"


def _chart(results: dict, path: Path) -> None:
    """One panel for each threshold, each with its own cost scale: they differ by far."""
    curves = results["curves"]
    # A fixed salt and no date: the same results give the same bytes.
    with matplotlib.rc_context({"svg.hashsalt": "cost-curve", "font.size": 10}):
        figure = Figure(figsize=(9, 2.9 * len(curves)), facecolor=SURFACE, layout="constrained")
        panels = figure.subplots(len(curves), 1, squeeze=False)[:, 0]
        for panel, (action, points) in zip(panels, curves.items(), strict=True):
            x = [point[0] for point in points]
            y = [point[1] / 100_000 for point in points]  # thousands of USD
            chosen = results["thresholds"][action]
            at = y[x.index(chosen)]
            panel.set_facecolor(SURFACE)
            panel.plot(x, y, color=SERIES, linewidth=2)
            panel.plot(chosen, at, "o", color=SERIES, markersize=9, markeredgecolor=SURFACE)
            panel.annotate(
                f"chosen {chosen:g}: ${at:,.1f}k",
                (chosen, at),
                xytext=(0, 12),
                textcoords="offset points",
                ha="center",
                color=INK,
            )
            panel.set_xscale("logit")  # the thresholds crowd at both ends
            ticks = [t for t in (0.001, 0.01, 0.1, 0.5, 0.9, 0.99) if x[0] <= t <= x[-1]]
            panel.xaxis.set_major_locator(FixedLocator(ticks))
            panel.xaxis.set_major_formatter(FuncFormatter(lambda t, _: f"{t:g}"))
            panel.xaxis.set_minor_locator(NullLocator())
            panel.set_title(f"{action} threshold", loc="left", color=INK)
            panel.set_ylabel("expected cost, $ thousands", color=MUTED)
            panel.margins(y=0.2)
            panel.grid(axis="y", color=GRIDLINE, linewidth=0.8)
            panel.tick_params(colors=MUTED, length=0)
            for side, spine in panel.spines.items():
                spine.set_visible(side == "bottom")
                spine.set_color(GRIDLINE)
        panels[-1].set_xlabel("score threshold", color=MUTED)
        figure.savefig(path, format="svg", metadata={"Date": None})


def _usd(cents: float) -> str:
    return f"${cents / 100:,.0f}"


def _count(value: float) -> str:
    return f"{value:,.0f}"


def _thresholds(thresholds: dict | None) -> str:
    if thresholds is None:
        return "none meets the cap"
    return " / ".join(
        f"{thresholds[a]:g}" if a in thresholds else "never" for a in cost.THRESHOLD_ACTIONS
    )


def _table(header: list[str], rows: list[list[str]]) -> str:
    lines = [header, ["---"] * len(header), *rows]
    return "\n".join("| " + " | ".join(line) + " |" for line in lines)


def _comparison(results: dict, period: str) -> str:
    names = {
        results["champion"]: f"Champion rules alone (`{results['champion']}`)",
        results["rules"]: f"Challenger rules alone (`{results['rules']}`)",
        results["model"]: f"Model alone (`{results['model']}`)",
        challenger.name(results["rules"], results["model"]): "Both (the challenger)",
    }
    reports = results[period]
    total = reports[results["champion"]]["fraud"]
    rows = []
    for key, name in names.items():
        r = reports[key]
        rows.append(
            [
                name,
                _count(r["fraud_caught"]["count"]),
                _usd(r["fraud_caught"]["cents"]),
                _count(r["false_positives"]["count"]),
                _usd(r["false_positives"]["cents"]),
                _count(r["genuine_not_approved"]["count"]),
                _usd(r["genuine_not_approved"]["cents"]),
                f"{r['review_rate']:.2%}",
                _usd(r["cost_cents"]),
            ]
        )
    header = [
        "",
        "Fraud caught",
        "Fraud caught, $",
        "False positives",
        "False positives, $",
        "Genuine not approved",
        "Genuine not approved, $",
        "Review rate",
        "Cost",
    ]
    return (
        f"{results['payments'][period]:,} payments, {_count(total['count'])} of them fraud,"
        f" {_usd(total['cents'])}.\n\n" + _table(header, rows)
    )


def _against_the_model_alone(results: dict) -> str:
    alone = results["test"][results["model"]]["cost_cents"]
    both = results["test"][challenger.name(results["rules"], results["model"])]["cost_cents"]
    if alone >= both:
        return ""
    return (
        f"**At these thresholds the model alone costs {_usd(both - alone)} less than rules and"
        " model together.**"
        " It is not a choice open to us: rules stay, as the guaranteed hard block and the"
        " decision when there is no model"
        " ([ADR 0011](adr/0011-rules-first-most-restrictive-wins.md)).\n\n"
    )


def _by_decision(results: dict) -> str:
    rows = []
    for key, report in results["test"].items():
        for action, d in report["decisions"].items():
            rows.append(
                [
                    f"`{key}`",
                    action,
                    _count(d["fraud"]["count"]),
                    _usd(d["fraud"]["cents"]),
                    _count(d["genuine"]["count"]),
                    _usd(d["genuine"]["cents"]),
                ]
            )
    return _table(["", "Decision", "Fraud", "Fraud, $", "Genuine", "Genuine, $"], rows)


def _page(results: dict) -> str:
    p = results["parameters"]
    chosen = _table(
        ["Proposes", "Score at or above"],
        [[a, f"{t:g}"] for a, t in results["thresholds"].items()],
    )
    parameters = _table(["Parameter", "Value"], [[f"`{k}`", str(v)] for k, v in p.items()])
    sensitivity = _table(
        [
            "Parameter",
            "Value",
            "Champion",
            "Challenger, published thresholds",
            "Re-chosen thresholds (step up / review / decline)",
            "Challenger, re-chosen",
        ],
        [
            [
                f"`{row['parameter']}`",
                str(row["value"]),
                _usd(row["champion_cents"]),
                _usd(row["published_cents"])
                + (" (over the cap)" if row["published_over_cap"] else ""),
                _thresholds(row["thresholds"]),
                "" if row["rechosen_cents"] is None else _usd(row["rechosen_cents"]),
            ]
            for row in results["sensitivity"]
        ],
    )
    return f"""<!-- Written by `uv run python -m fraud.cost_curve` (ml/). Do not edit. -->

# Cost curve and score thresholds

What each way of deciding would cost, and the score thresholds of rule set `{results["rules"]}`
([#175](https://github.com/stvijayanand/plumb/issues/175)). The thresholds are chosen on the
validation period and reported on the test period. `{results["rules"]}` with `{results["model"]}`
is a **challenger**: it decides nothing live.

## Thresholds

{chosen}

They cost least on the validation period among those that review at most
{p["review_rate_cap"]:.0%} of payments, rules' reviews included. Of equal ones, the highest.
The search tried {GRID[0]:g} to 0.009 in steps of 0.001, then 0.01 to {GRID[-1]:g} in steps of 0.01.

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

Parameters, `{p["version"]}` ([file](../ml/src/fraud/{p["version"]}.json)):

{parameters}

**Fraud caught** and **false positives** are expectations: a step-up stops only part of the
fraud it meets and loses only part of the genuine payers, and a review is taken to end in the
right answer. **Genuine not approved** counts every genuine payment stepped up, reviewed or
declined. Amounts are the payments' own.

## Test period

{_comparison(results, "test")}

The model alone is read with the same thresholds, which were chosen for rules and model together,
not for it.

{_against_the_model_alone(results)}By decision:

{_by_decision(results)}

## Validation period

Where the thresholds were chosen, so these flatter them.

{_comparison(results, "validation")}

## Sensitivity

Each parameter changed alone, on the test period. The challenger is costed with the published
thresholds, and with thresholds chosen again on validation under the changed value. A cap below
the share the rules review alone can only be met by declining what they would review.

{sensitivity}

## What these numbers are not

- **The data is synthetic** (Sparkov, [`ml/`](../ml/README.md)), with one merchant, cards only
  and no countries, so the geography rule never fires. Real payments would give other numbers.
- **A review is assumed always right.** Real analysts miss fraud and decline genuine payers.
- **Validation also chose the model** (its parameters and when training stopped), so its
  scores there are a little better than on new data.
- **`{results["rules"]}` reviews an amount over 10 times the payer's median, `{results["champion"]}`
  over 5 times.** At 5 times the rules alone reviewed more than the cap, and a score can only
  tighten a rule, so no thresholds could have met it. Compare the two rules-alone rows for what
  that change gives up when the model is not there to make it up.
"""


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--raw", type=Path, default=DATA / "raw", help="the dataset's CSV files")
    parser.add_argument("--out", type=Path, default=DOCS)
    parser.add_argument("--workers", type=int, default=4)
    args = parser.parse_args(argv)

    sparkov.fetch(args.raw)
    results = run(sparkov.read(args.raw), cost.load(), args.workers)
    publish(results, args.out)
    print(f"thresholds {results['thresholds']}")
    for key, report in results["test"].items():
        print(f"{key:<20}{_usd(report['cost_cents']):>12} review {report['review_rate']:.2%}")


if __name__ == "__main__":
    main()
