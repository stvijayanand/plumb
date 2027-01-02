"""The decisions of a held-out run: what fraud.replay_harness writes and fraud.shadow_report
reads."""

from dataclasses import asdict, dataclass
from datetime import datetime
from pathlib import Path

import pyarrow as pa
import pyarrow.parquet as pq


@dataclass(frozen=True)
class Decided:
    """One held-out payment: what the log holds for it, and its label."""

    transaction_id: str
    decided_at: datetime
    amount_cents: int
    champion: str
    challenger: str
    score: float
    scoring_ms: float  # what the challenger took, as the shadow scorer measured it
    is_fraud: bool


def save(decided: list[Decided], path: Path) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    pq.write_table(pa.Table.from_pylist([asdict(d) for d in decided]), path)


def load(path: Path) -> list[Decided]:
    return [Decided(**row) for row in pq.read_table(path).to_pylist()]
