#!/usr/bin/env python3
"""Markdown tables from a run's report.json: python loadtest/report.py loadtest/results/<stamp>/report.json"""

import json
import sys


def ms(x):
    return x if isinstance(x, str) else ("-" if x is None else f"{x * 1000:.0f}")


def main(path: str) -> None:
    report = json.load(open(path))
    print("| Rate (/s) | Run | Samples (API / risk) | API p50 | p95 | p99 | p99.9 | Risk p50 | p95 | p99 | p99.9 | Dropped | Peak CPU % (top 3) |")
    print("| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |")
    for e in sorted(report["runs"], key=lambda e: (e["rate"], e["run"])):
        a, r = e["latency"]["payment_api"], e["latency"]["risk_server"]
        top = sorted(e["cpu_percent"].items(), key=lambda kv: -kv[1]["max"])
        top = [(n.removeprefix("plumb-").removesuffix("-1"), v["max"]) for n, v in top if n.startswith("plumb-")][:3]
        print(f"| {e['rate']} | {e['run']} | {a['count']} / {r['count']} | " + " | ".join(ms(a[k]) for k in ("p50", "p95", "p99", "p99.9"))
              + " | " + " | ".join(ms(r[k]) for k in ("p50", "p95", "p99", "p99.9"))
              + f" | {e['k6']['dropped_iterations']} | " + ", ".join(f"{n} {v:.0f}" for n, v in top) + " |")
    print()
    print("| Rate (/s) | Run | Burst attempts from the 10th | Declined | Attempts 1-9 declined | Risk decisions (approve / step_up / review / decline) |")
    print("| --- | --- | --- | --- | --- | --- |")
    for e in sorted(report["runs"], key=lambda e: (e["rate"], e["run"])):
        k, d = e["k6"], e["risk_decisions"]
        print(f"| {e['rate']} | {e['run']} | {k['burst_after_threshold']} | {k['burst_after_threshold_declined']} | {k['burst_before_threshold_declined']} | "
              + " / ".join(str(d.get(x, 0)) for x in ("approve", "step_up", "review", "decline")) + " |")


if __name__ == "__main__":
    main(sys.argv[1])
