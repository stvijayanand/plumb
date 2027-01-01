"""Plumb's fraud model: its training data, training and evaluation."""

import os

# MLflow reports usage to its makers unless told not to before it is imported.
os.environ.setdefault("MLFLOW_DISABLE_TELEMETRY", "true")
