"""How well a model ranks fraud: precision-recall AUC, and the share of fraud caught when only
a fixed share of payments may be reviewed. Accuracy and ROC AUC flatter any model when 1
payment in 200 is fraud, so neither is reported."""

from collections.abc import Sequence

import numpy as np
from sklearn.metrics import average_precision_score

# Up to the design doc's review cap, about 2% of payments.
REVIEW_RATES = (0.005, 0.01, 0.02)


def metrics(is_fraud: Sequence[bool], scores: Sequence[float]) -> dict[str, float]:
    return {
        "pr_auc": float(average_precision_score(is_fraud, scores)),
        # What a random ranking's PR AUC would be: PR AUC only means something beside it.
        "fraud_rate": float(np.mean(is_fraud)),
        **{f"recall_at_{r * 100:g}pct": recall_at(r, is_fraud, scores) for r in REVIEW_RATES},
    }


def recall_at(rate: float, is_fraud: Sequence[bool], scores: Sequence[float]) -> float:
    """The share of fraud at or above the lowest threshold that reviews at most `rate` of the
    payments."""
    fraud, scores = np.asarray(is_fraud, bool), np.asarray(scores, float)
    allowed = int(rate * len(scores) + 1e-9)  # 1e-9: 0.3 * 10 is a hair under 3
    values, counts = np.unique(scores, return_counts=True)
    within = np.cumsum(counts[::-1]) <= allowed
    if not within.any():
        return 0.0
    threshold = values[::-1][within][-1]
    return float(fraud[scores >= threshold].sum() / fraud.sum())
