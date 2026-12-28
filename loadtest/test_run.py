"""Unit tests for run.py's placement: python -m unittest discover -s loadtest"""

import unittest
from pathlib import Path

import run


class SameBox(unittest.TestCase):
    place = run.Placement()

    def test_stack_commands_run_here(self):
        self.assertEqual(self.place.stack_command("docker", "info"), ["docker", "info"])

    def test_metrics_on_localhost(self):
        self.assertEqual((self.place.orch, self.place.risk), ("http://localhost:8080", "http://localhost:8090"))

    def test_k6_in_docker_on_the_stack_network_targets_the_service_name(self):
        cmd = self.place.k6_command("payments.js", {"RATE": 10}, None, network="plumb_default")
        self.assertEqual(cmd[:5], ["docker", "run", "--rm", "--network", "plumb_default"])
        self.assertIn("BASE_URL=http://orchestrator:8080", cmd)
        self.assertIn("RATE=10", cmd)
        self.assertEqual(cmd[-1], "/loadtest/k6/payments.js")


class OffBox(unittest.TestCase):
    place = run.Placement(stack_url="http://10.0.1.20", stack_ssh="ubuntu@10.0.1.20", stack_dir="~/plumb", k6_mode="binary")

    def test_stack_commands_go_over_ssh_into_the_repository(self):
        cmd = self.place.stack_command("docker", "compose", "exec", "-T", "risk", "python", "-m", "risk.replay")
        self.assertEqual(cmd[:4], ["ssh", "-o", "BatchMode=yes", "ubuntu@10.0.1.20"])
        self.assertEqual(cmd[4], "cd ~/plumb && docker compose exec -T risk python -m risk.replay")

    def test_arguments_with_spaces_and_templates_survive_the_remote_shell(self):
        cmd = self.place.stack_command("docker", "stats", "--format", "{{.Name}} {{.CPUPerc}}")
        self.assertEqual(cmd[4], "cd ~/plumb && docker stats --format '{{.Name}} {{.CPUPerc}}'")

    def test_a_directory_with_spaces_is_quoted(self):
        place = run.Placement(stack_ssh="h", stack_dir="/srv/my plumb", k6_mode="binary")
        self.assertEqual(place.stack_command("ls")[4], "cd '/srv/my plumb' && ls")

    def test_metrics_and_k6_target_the_stack_host(self):
        self.assertEqual(self.place.orch, "http://10.0.1.20:8080")
        self.assertEqual(self.place.risk, "http://10.0.1.20:8090")
        summary = run.HERE / "results" / "x" / "k6.json"
        cmd = self.place.k6_command("seed.js", {}, summary)
        self.assertEqual(cmd[:2], ["k6", "run"])
        self.assertIn("BASE_URL=http://10.0.1.20:8080", cmd)
        self.assertEqual(Path(cmd[-2]), run.HERE / "k6" / "seed.js")
        self.assertEqual(cmd[-1], f"--summary-export={summary}")


if __name__ == "__main__":
    unittest.main()
