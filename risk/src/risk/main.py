"""uvicorn entry point: `uvicorn risk.main:app`."""

from risk.app import create_app
from risk.config import Settings

app = create_app(Settings.from_env())
