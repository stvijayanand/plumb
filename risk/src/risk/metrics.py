"""The risk service's Prometheus metrics, served at GET /metrics.

One registry per app, so two apps in a process (tests) don't share counts.

- risk_decision_duration_seconds: histogram of the decision endpoint's own server span, from
  request in to reply out, for every request answered with a decision (a replay of a logged
  attempt included; a 422 or 503 is no decision). The 50 ms risk budget (design doc section 10)
  is a bucket edge.
- risk_decisions_total{decision}: decisions made and logged, by outcome. A replay of a logged
  attempt isn't a new decision.
- risk_rules_fired_total{reason_code}: rules that fired in those decisions, by reason code.
"""

from prometheus_client import CollectorRegistry, Counter, Histogram, generate_latest

# Fine enough around the 50 ms budget for the load test (loadtest/) to read p99.9 from.
LATENCY_BUCKETS = (
    0.001,
    0.0025,
    0.005,
    0.0075,
    0.01,
    0.015,
    0.02,
    0.025,
    0.03,
    0.035,
    0.04,
    0.045,
    0.05,
    0.06,
    0.075,
    0.1,
    0.15,
    0.25,
    0.5,
    1.0,
)


class Metrics:
    def __init__(self) -> None:
        self.registry = CollectorRegistry()
        self.decision_duration = Histogram(
            "risk_decision_duration_seconds",
            "Decision endpoint server span, for requests answered with a decision",
            buckets=LATENCY_BUCKETS,
            registry=self.registry,
        )
        self.decisions = Counter(
            "risk_decisions",
            "Decisions made and logged, by outcome",
            ["decision"],
            registry=self.registry,
        )
        self.rules_fired = Counter(
            "risk_rules_fired",
            "Rules that fired in decisions made, by reason code",
            ["reason_code"],
            registry=self.registry,
        )

    def decided(self, decision: str, reason_codes: list[str]) -> None:
        self.decisions.labels(decision).inc()
        for code in reason_codes:
            self.rules_fired.labels(code).inc()

    def exposition(self) -> bytes:
        return generate_latest(self.registry)
