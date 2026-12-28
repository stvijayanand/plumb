# loadtest

The Phase 3 load test ([#155](https://github.com/stvijayanand/plumb/issues/155)); the report is [`docs/load-test-phase3.md`](../docs/load-test-phase3.md).

- `k6/seed.js`: merchants and API keys through the admin API, then the returning payers' history, built by real card payments.
- `k6/payments.js`: the measured traffic, genuine payers plus card-testing bursts, at a constant arrival rate (`RATE`, `DURATION`).
- `run.py`: seeds, warms up, runs rounds over the rates, scrapes the services' own metrics before and after each run (the orchestrator's `/actuator/prometheus`, the risk service's `/metrics`), then replays the whole decision log. Standard-library Python and Docker (it runs k6 from the `grafana/k6` image on the Compose network).
- `report.py`: markdown tables from a run's `report.json`.
- `results/<stamp>/report.json`: a run's numbers.

Start the stack first (`docker compose up -d --build --wait`). Latencies are read from the services' histograms, not k6's timings.
