"""The risk service's Prometheus metrics, served at GET /metrics.

One registry per app, so two apps in a process (tests) don't share counts.

- risk_decision_duration_seconds: histogram of the decision endpoint's own server span, from
  request in to reply out, for every request answered with a decision (a replay of a logged
  attempt included; a 422 or 503 is no decision). The 50 ms risk budget (design doc section 10)
  is a bucket edge.
- risk_decisions_total{decision}: decisions made and logged, by outcome. A replay of a logged
  attempt isn't a new decision.
- risk_rules_fired_total{reason_code}: rules that fired in those decisions, by reason code.
- risk_features_parked_events: gauge of the features consumer's events in `dead_letter` not
  yet redriven.
- risk_features_consumer_lag{partition}: gauge of the `payments` events the consumer group has
  not committed, by partition. A parked event is committed, so it is not lag.
- risk_shadow_parked_events: gauge of the shadow scorer's events in `shadow_dead_letter` not
  yet redriven. Nothing here counts a shadow decision: the live counters are live only.
- risk_outbox_oldest_unpublished_age_seconds: gauge of how long the oldest outbox row not yet
  published has waited, 0 if none is waiting.

The features consumer, the shadow scorer and the outbox relay are other processes, so their
health is read at scrape time from what they leave behind. A value that can't be read is left
out, never reported as 0.
"""

from prometheus_client import CollectorRegistry, Counter, Histogram, generate_latest
from prometheus_client.core import GaugeMetricFamily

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

    def exposition(self, *health) -> bytes:
        """The service's own metrics, then each health collector's."""
        return b"".join(generate_latest(c) for c in (self.registry, *health))


class FeaturesHealth:
    """The features consumer's gauges for one scrape, in the shape generate_latest reads."""

    def __init__(self, lag: dict[int, int] | None, parked: int | None) -> None:
        self._lag = lag
        self._parked = parked

    def collect(self):
        if self._lag is not None:
            lag = GaugeMetricFamily(
                "risk_features_consumer_lag",
                "Events on the payments topic the features consumer has not committed",
                labels=["partition"],
            )
            for partition, events in sorted(self._lag.items()):
                lag.add_metric([str(partition)], events)
            yield lag
        if self._parked is not None:
            yield GaugeMetricFamily(
                "risk_features_parked_events",
                "Events the features consumer parked in dead_letter and has not redriven",
                value=self._parked,
            )


class ShadowHealth:
    """The shadow scorer's gauge for one scrape, in the shape generate_latest reads."""

    def __init__(self, parked: int | None) -> None:
        self._parked = parked

    def collect(self):
        if self._parked is not None:
            yield GaugeMetricFamily(
                "risk_shadow_parked_events",
                "Events the shadow scorer parked in shadow_dead_letter and has not redriven",
                value=self._parked,
            )


class OutboxHealth:
    """The outbox relay's gauge for one scrape, in the shape generate_latest reads."""

    def __init__(self, oldest_unpublished_age: float | None) -> None:
        self._age = oldest_unpublished_age

    def collect(self):
        if self._age is not None:
            yield GaugeMetricFamily(
                "risk_outbox_oldest_unpublished_age_seconds",
                "Age of the oldest outbox row not yet published, 0 if none",
                value=self._age,
            )
