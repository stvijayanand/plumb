# loadtest

The Phase 3 load test ([#155](https://github.com/stvijayanand/plumb/issues/155)); the report is [`docs/load-test-phase3.md`](../docs/load-test-phase3.md).

- `k6/seed.js`: merchants and API keys through the admin API, then the returning payers' history, built by real card payments.
- `k6/payments.js`: the measured traffic, genuine payers plus card-testing bursts, at a constant arrival rate (`RATE`, `DURATION`).
- `run.py`: seeds, warms up, runs rounds over the rates, scrapes the services' own metrics before and after each run (the orchestrator's `/actuator/prometheus`, the risk service's `/metrics`), then replays the whole decision log. Standard-library Python and Docker (it runs k6 from the `grafana/k6` image on the Compose network).
- `report.py`: markdown tables from a run's `report.json`.
- `test_run.py`: unit tests for `run.py`'s placement (`python -m unittest discover -s loadtest`).
- `results/<stamp>/report.json`: a run's numbers.

Start the stack first (`docker compose up -d --build --wait`). Latencies are read from the services' histograms, not k6's timings.

## Placement

Same box (the default): run `run.py` next to the stack; k6 runs in Docker on the stack's network.

Off-box (design doc section 13, rule 2): run `run.py` on the load-generator machine, with the [k6 binary](https://grafana.com/docs/k6/latest/set-up/install-k6/) on its PATH and a clone of this repository. It reaches the stack's host over SSH (key-based: `BatchMode` is on, so a password prompt fails instead of hanging) for the `docker` commands, which run in the stack's repository, and over HTTP for the metrics. The stack host's ports 8080 and 8090 must be open to the load generator.

```
python loadtest/run.py --k6 binary --stack-url http://10.0.1.20 \
    --stack-ssh ubuntu@10.0.1.20 --stack-dir ~/plumb
```

`report.json` records the placement (`environment.placement`).

On Windows, run it with an `SSLKEYLOGFILE` environment variable unset: with it set, Python's OpenSSL aborts the process (`OPENSSL_Uplink ... no OPENSSL_Applink`) when urllib first builds its SSL context, even for plain-HTTP requests.
