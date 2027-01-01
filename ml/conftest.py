import fraud  # noqa: F401  before any test imports mlflow: it turns its telemetry off

# The risk service's own fixtures: its containers, settings and injected clock.
pytest_plugins = ["tests.conftest"]
