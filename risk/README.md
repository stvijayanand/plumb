# Risk decision service

Plumb's risk decision service ([#146](https://github.com/stvijayanand/plumb/issues/146)): a Python FastAPI service. `POST /v1/decisions` decides an attempt, `GET /v1/decisions/{attempt_id}` reads the logged decision and `POST /v1/decisions/{attempt_id}/replay` replays it. Run its tests from this directory with `uv run python -m pytest`.

## Metrics

`GET /metrics` serves Prometheus text. Each app keeps its own registry.

| Metric | Type | Labels | What it measures |
| --- | --- | --- | --- |
| `risk_decision_duration_seconds` | histogram | none | The decision endpoint's own server span, from request in to reply out, for each request answered with a decision (a replay of a logged attempt included; a 422 or 503 is not one). Design doc section 10's 50 ms risk budget is the `le="0.05"` bucket. |
| `risk_decisions_total` | counter | `decision` (`approve`, `step_up`, `review`, `decline`) | Decisions made and logged, by outcome. A replay of an attempt already decided is not a new decision. |
| `risk_rules_fired_total` | counter | `reason_code` | Rules that fired in those decisions, by reason code. |

Not yet exported, because the features consumer they describe doesn't exist: the consumer's lag and its parked count (#146 ticket H, second half).
