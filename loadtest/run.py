#!/usr/bin/env python3
"""The Phase 3 load test (#155): seeds, warms up, runs stepped arrival rates and reads the latencies
from the services' own metrics, then replays the whole decision log.

Needs the Compose stack up (`docker compose up -d --build --wait`) and Python 3.10+ (standard
library only). Two placements:

- Same box (the default): run here, next to the stack; k6 runs from the grafana/k6 image on the
  stack's network.
- Off-box (design doc section 13, rule 2): run on the load-generator machine, with the k6 binary
  installed there, and reach the stack's host over SSH (key-based, non-interactive) for its
  `docker` commands and over HTTP for its metrics:

      python loadtest/run.py --stack-ssh ubuntu@10.0.1.20 --stack-dir ~/plumb \
          --stack-url http://10.0.1.20 --k6 binary

  The stack host's ports 8080 and 8090 must be reachable from this machine.

    python loadtest/run.py                      # seed, warm up, 3 rounds over the default steps
    python loadtest/run.py --steps 50,100 --runs 3 --duration 60 --skip-seed

Each run is one k6 invocation at a constant arrival rate. Latencies are the histogram deltas of
`payments.create.duration` (the orchestrator's create latency without PspGateway time) and
`risk.client.duration` on the orchestrator's /actuator/prometheus, and of the risk service's own
`risk_decision_duration_seconds` on its /metrics: never k6's client timings.
"""

import argparse
import json
import os
import platform
import re
import shlex
import subprocess
import sys
import threading
import time
import urllib.request
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path

HERE = Path(__file__).resolve().parent
K6_IMAGE = "grafana/k6:1.4.0"


@dataclass(frozen=True)
class Placement:
    """Where the stack and k6 are, and how to reach each."""

    stack_url: str = "http://localhost"  # the stack's host, as this machine reaches it
    stack_ssh: str | None = None  # an ssh destination for the stack's host; None: it is this machine
    stack_dir: str = "~/plumb"  # the repository on the stack's host, with --stack-ssh
    k6_mode: str = "docker"  # docker: grafana/k6 on the stack's network; binary: the k6 on PATH here

    @property
    def orch(self) -> str:
        return f"{self.stack_url}:8080"

    @property
    def risk(self) -> str:
        return f"{self.stack_url}:8090"

    @property
    def k6_base_url(self) -> str:
        """The orchestrator as k6 reaches it."""
        return "http://orchestrator:8080" if self.k6_mode == "docker" else self.orch

    def stack_command(self, *args: str) -> list[str]:
        """A command to run on the stack's host, in its repository."""
        if self.stack_ssh is None:
            return list(args)
        # ~ stays unquoted so the remote shell expands it.
        directory = self.stack_dir if self.stack_dir.startswith("~") else shlex.quote(self.stack_dir)
        return ["ssh", "-o", "BatchMode=yes", self.stack_ssh, f"cd {directory} && {shlex.join(args)}"]

    def k6_command(self, script: str, env: dict, summary: Path | None, network: str | None = None) -> list[str]:
        env = {"BASE_URL": self.k6_base_url, **env}
        if self.k6_mode == "docker":
            cmd = ["docker", "run", "--rm", "--network", network, "-v", f"{HERE}:/loadtest"]
            for key, value in env.items():
                cmd += ["-e", f"{key}={value}"]
            cmd += [K6_IMAGE, "run", "--quiet", "--no-usage-report", f"/loadtest/k6/{script}"]
            if summary:
                cmd += [f"--summary-export=/loadtest/{summary.relative_to(HERE).as_posix()}"]
            return cmd
        cmd = ["k6", "run", "--quiet", "--no-usage-report"]
        for key, value in env.items():
            cmd += ["-e", f"{key}={value}"]
        cmd += [str(HERE / "k6" / script)]
        if summary:
            cmd += [f"--summary-export={summary}"]
        return cmd


PLACE = Placement()

HISTOGRAMS = {
    "payment_api": ("orch", "payments_create_duration_seconds"),
    "risk_client": ("orch", "risk_client_duration_seconds"),
    "risk_server": ("risk", "risk_decision_duration_seconds"),
}
SAMPLE = re.compile(r'^([a-zA-Z_:][a-zA-Z0-9_:]*)(?:\{([^}]*)\})?\s+(\S+)')


def get(url: str) -> str:
    with urllib.request.urlopen(url, timeout=10) as response:
        return response.read().decode()


def parse(text: str) -> dict:
    """Every sample as {(name, labels string): value}."""
    samples = {}
    for line in text.splitlines():
        if line.startswith("#"):
            continue
        m = SAMPLE.match(line)
        if m:
            samples[(m.group(1), m.group(2) or "")] = float(m.group(3))
    return samples


def snapshot() -> dict:
    return {"orch": parse(get(f"{PLACE.orch}/actuator/prometheus")), "risk": parse(get(f"{PLACE.risk}/metrics")), "at": time.time()}


def buckets(samples: dict, base: str) -> list[tuple[float, float]]:
    out = []
    for (name, labels), value in samples.items():
        if name == f"{base}_bucket":
            le = re.search(r'le="([^"]+)"', labels).group(1)
            out.append((float("inf") if le == "+Inf" else float(le), value))
    return sorted(out)


def delta_buckets(before: dict, after: dict, source: str, base: str) -> list[tuple[float, float]]:
    prior = dict(buckets(before[source], base))
    return [(le, count - prior.get(le, 0.0)) for le, count in buckets(after[source], base)]


def quantile(cumulative: list[tuple[float, float]], q: float):
    """The q-quantile in seconds, interpolated inside its bucket (as Prometheus's histogram_quantile
    does); None if no samples; the last finite edge, as '>' if it falls in the +Inf bucket."""
    if not cumulative or cumulative[-1][1] <= 0:
        return None
    rank = q * cumulative[-1][1]
    lower, lower_count = 0.0, 0.0
    for le, count in cumulative:
        if count >= rank:
            if le == float("inf"):
                return f">{lower}"
            if count == lower_count:
                return lower
            return lower + (le - lower) * (rank - lower_count) / (count - lower_count)
        lower, lower_count = le, count
    return None


def latency(before: dict, after: dict, source: str, base: str) -> dict:
    cumulative = delta_buckets(before, after, source, base)
    return {
        "count": int(cumulative[-1][1]) if cumulative else 0,
        **{label: quantile(cumulative, q) for label, q in (("p50", 0.5), ("p95", 0.95), ("p99", 0.99), ("p99.9", 0.999))},
    }


def counter_delta(before: dict, after: dict, source: str, name: str) -> dict:
    out = {}
    for (n, labels), value in after[source].items():
        if n == name:
            out[labels] = value - before[source].get((n, labels), 0.0)
    return out


def sh(*args: str, check=True) -> subprocess.CompletedProcess:
    """Runs a command on the stack's host, in its repository."""
    return subprocess.run(PLACE.stack_command(*args), capture_output=True, text=True, check=check, cwd=HERE.parent)


def network() -> str:
    cid = sh("docker", "compose", "ps", "-q", "orchestrator").stdout.strip()
    nets = sh("docker", "inspect", "-f", "{{range $k,$v := .NetworkSettings.Networks}}{{$k}} {{end}}", cid).stdout.split()
    return nets[0]


def k6(script: str, env: dict, summary: Path | None = None) -> subprocess.CompletedProcess:
    """Runs k6 here: in Docker on the stack's network, or the k6 binary (off-box)."""
    cmd = PLACE.k6_command(script, env, summary, network() if PLACE.k6_mode == "docker" else None)
    return subprocess.run(cmd, capture_output=True, text=True, cwd=HERE.parent)


class CpuSampler(threading.Thread):
    """Peak and mean CPU % per container (100% = one core) from `docker stats`, every few seconds."""

    def __init__(self):
        super().__init__(daemon=True)
        self.samples: dict[str, list[float]] = {}
        self.stopped = threading.Event()

    def run(self):
        while not self.stopped.is_set():
            out = sh("docker", "stats", "--no-stream", "--format", "{{.Name}} {{.CPUPerc}}", check=False).stdout
            for line in out.splitlines():
                name, _, pct = line.partition(" ")
                try:
                    self.samples.setdefault(name, []).append(float(pct.strip().rstrip("%")))
                except ValueError:
                    pass

    def summary(self) -> dict:
        return {n: {"mean": round(sum(v) / len(v), 1), "max": round(max(v), 1)} for n, v in self.samples.items() if v}


def wait_for_features(timeout=600):
    """Waits until the features consumer has read every event on the payments topic."""
    deadline = time.time() + timeout
    while time.time() < deadline:
        out = sh("docker", "compose", "exec", "-T", "kafka", "/opt/kafka/bin/kafka-consumer-groups.sh",
                 "--bootstrap-server", "localhost:9092", "--describe", "--all-groups", check=False).stdout
        lags = [int(cols[5]) for line in out.splitlines() if (cols := line.split()) and len(cols) >= 6 and cols[1] == "payments" and cols[5].isdigit()]
        if lags and sum(lags) == 0:
            return
        time.sleep(3)
    sys.exit("the features consumer did not catch up")


def environment() -> dict:
    info = json.loads(sh("docker", "info", "--format", "{{json .}}").stdout)
    images = sh("docker", "compose", "images", "--format", "json").stdout
    return {
        "docker_cpus": info["NCPU"], "docker_memory_gib": round(info["MemTotal"] / 2**30, 1),
        "docker_server": info["ServerVersion"], "docker_os": info["OperatingSystem"], "docker_kernel": info["KernelVersion"],
        "images": images.strip(),
        "placement": {"stack_url": PLACE.stack_url, "stack_ssh": PLACE.stack_ssh, "k6": PLACE.k6_mode,
                      "k6_off_box": PLACE.stack_ssh is not None, "k6_host": platform.node(), "k6_host_cpus": os.cpu_count()},
    }


def run_step(rate: int, duration: int, label: str, run_id: str, out: Path) -> dict:
    sampler = CpuSampler()
    before = snapshot()
    sampler.start()
    summary = out / f"k6-{label}.json"
    result = k6("payments.js", {"RATE": rate, "DURATION": f"{duration}s", "RUN_ID": run_id}, summary)
    sampler.stopped.set()
    time.sleep(3)  # in-flight requests, the capture worker's first pass
    after = snapshot()
    if result.returncode != 0:
        print(result.stdout, result.stderr, file=sys.stderr)
    k6_metrics = json.loads(summary.read_text())["metrics"] if summary.exists() else {}
    count = lambda name: int(k6_metrics.get(name, {}).get("count", 0))  # noqa: E731
    decisions = {re.search(r'decision="([^"]+)"', k)[1]: int(v) for k, v in counter_delta(before, after, "risk", "risk_decisions_total").items()}
    fired = {re.search(r'reason_code="([^"]+)"', k)[1]: int(v) for k, v in counter_delta(before, after, "risk", "risk_rules_fired_total").items()}
    return {
        "rate": rate, "label": label, "duration_s": duration,
        "latency": {name: latency(before, after, src, base) for name, (src, base) in HISTOGRAMS.items()},
        "k6": {
            "genuine_sent": count("lt_genuine_sent"), "genuine_2xx": count("lt_genuine_2xx"), "genuine_429_503": count("lt_genuine_429_503"), "genuine_402": count("lt_genuine_402"),
            "genuine_other": count("lt_genuine_other"),
            "dropped_iterations": count("dropped_iterations"),
            "burst_before_threshold": count("lt_burst_before_threshold"), "burst_before_threshold_declined": count("lt_burst_before_threshold_declined"),
            "burst_after_threshold": count("lt_burst_after_threshold"), "burst_after_threshold_declined": count("lt_burst_after_threshold_declined"),
        },
        "risk_decisions": decisions, "rules_fired": fired,
        "cpu_percent": sampler.summary(),
    }


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--steps", default="25,50,100,150,200,300", help="arrival rates (genuine payments per second)")
    ap.add_argument("--runs", type=int, default=3)
    ap.add_argument("--duration", type=int, default=60, help="seconds per run")
    ap.add_argument("--warmup", type=int, default=45, help="seconds of warm-up, not measured")
    ap.add_argument("--warmup-rate", type=int, default=50)
    ap.add_argument("--skip-seed", action="store_true")
    ap.add_argument("--stack-url", default="http://localhost", help="the stack's host as this machine reaches it (metrics, and k6 with --k6 binary)")
    ap.add_argument("--stack-ssh", help="ssh destination of the stack's host, when it is not this machine")
    ap.add_argument("--stack-dir", default="~/plumb", help="the repository on the stack's host (with --stack-ssh)")
    ap.add_argument("--k6", choices=["docker", "binary"], default="docker",
                    help="docker: grafana/k6 on the stack's network (same box); binary: the k6 on PATH here (off-box)")
    args = ap.parse_args()
    if args.stack_ssh and args.k6 == "docker":
        ap.error("--stack-ssh needs --k6 binary: k6 in Docker joins the stack's network, which is on this box only")
    global PLACE
    PLACE = Placement(stack_url=args.stack_url.rstrip("/"), stack_ssh=args.stack_ssh, stack_dir=args.stack_dir, k6_mode=args.k6)

    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    out = HERE / "results" / stamp
    out.mkdir(parents=True)
    report = {"started": stamp, "environment": environment(), "args": vars(args), "runs": []}

    if not args.skip_seed:
        print("seeding merchants and the returning payers' history...")
        seeded = k6("seed.js", {})
        if seeded.returncode != 0:
            print(seeded.stdout, seeded.stderr, file=sys.stderr)
            return 1
        print("waiting for the features consumer...")
        wait_for_features()
    print(f"warm-up: {args.warmup}s at {args.warmup_rate}/s")
    k6("payments.js", {"RATE": args.warmup_rate, "DURATION": f"{args.warmup}s", "RUN_ID": "warmup"})
    time.sleep(5)

    steps = [int(s) for s in args.steps.split(",")]
    for round_number in range(1, args.runs + 1):  # rounds, so drift is spread over the rates
        for rate in steps:
            label = f"rate{rate}-run{round_number}"
            print(f"{label}: {args.duration}s")
            entry = run_step(rate, args.duration, label, label, out)
            entry["run"] = round_number
            report["runs"].append(entry)
            api, risk = entry["latency"]["payment_api"], entry["latency"]["risk_server"]
            print(f"  payment API p99 {api['p99']}  risk server p99 {risk['p99']}  samples {api['count']}/{risk['count']}")
            (out / "report.json").write_text(json.dumps(report, indent=2))
            time.sleep(10)  # let the capture worker and the consumer drain

    print("replaying the whole decision log...")
    replay = sh("docker", "compose", "exec", "-T", "risk", "python", "-m", "risk.replay", check=False)
    report["replay"] = {"exit_code": replay.returncode, "stdout": replay.stdout.strip()[:2000], "stderr": replay.stderr.strip()[-500:]}
    count = sh("docker", "compose", "exec", "-T", "postgres", "psql", "-U", "postgres", "-d", "risk", "-Atc", "SELECT count(*) FROM risk.decision", check=False)
    report["replay"]["decisions_in_log"] = count.stdout.strip()
    (out / "report.json").write_text(json.dumps(report, indent=2))
    print(f"replay exit code {replay.returncode}: {replay.stderr.strip()}")
    print(f"results in {out}")
    return replay.returncode


if __name__ == "__main__":
    sys.exit(main())
