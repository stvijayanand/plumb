"""`python -m risk.rule_sets.manifest` prints the manifest for the released versions."""

import json

from risk.rule_sets import RELEASED, fingerprint

if __name__ == "__main__":
    print(json.dumps({v: fingerprint(v) for v in RELEASED}, indent=2))
