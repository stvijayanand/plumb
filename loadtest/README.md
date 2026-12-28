# loadtest

The Phase 3 load test ([#155](https://github.com/stvijayanand/plumb/issues/155)); the report is [`docs/load-test-phase3.md`](../docs/load-test-phase3.md).

- `k6/seed.js`: merchants and API keys through the admin API, then the returning payers' history, built by real card payments.
- `k6/payments.js`: the measured traffic, genuine payers plus card-testing bursts, at a constant arrival rate (`RATE`, `DURATION`).
- `run.py`: seeds, warms up, runs rounds over the rates, scrapes the services' own metrics before and after each run (the orchestrator's `/actuator/prometheus`, the risk service's `/metrics`), then replays the whole decision log. Standard-library Python and Docker (it runs k6 from the `grafana/k6` image on the Compose network).
- `report.py`: markdown tables from a run's `report.json`.
- `aws-wizard.sh`: the off-box run on AWS, step by step (below).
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

## On AWS: `aws-wizard.sh`

The reference environment of design doc section 13: a t4g.xlarge stack host (CPU credits unlimited) and a c7g.large k6 host in one availability zone in us-west-2. You run each step; the wizard says what it is about to do, asks before anything that starts billing or deletes, and keeps what it creates in a git-ignored `loadtest/.aws-run.env`.

```
bash loadtest/aws-wizard.sh              # 9 stages: preflight to teardown
bash loadtest/aws-wizard.sh --teardown   # only the teardown, e.g. after Ctrl-C
```

- Needs the AWS CLI v2, `ssh`, `scp` and `curl`, and a named AWS CLI profile for a limited IAM identity: **never the root user** (the wizard refuses one). The permissions it needs are listed at the top of the script.
- Cost: about $0.21/hour while both hosts are up (on demand), plus two 30 GB gp3 volumes; a full run is about 2 hours. Both hosts terminate themselves 3 hours after they boot, whatever the wizard does, and everything is tagged `project=plumb`. Teardown checks that nothing tagged so is left.
- The git ref both hosts clone must already contain the off-box `run.py` (#165).
- The results land in `loadtest/results/<stamp>/` with the k6 host's `run.log`.

Not yet tried for real: the stack has not been built on arm64 before, and the k6 release file name (`k6-v1.4.0-linux-arm64.tar.gz`) and the Ubuntu 24.04 arm64 SSM parameter are as documented, not tested here. A failure there stops the wizard with the host to look at.
