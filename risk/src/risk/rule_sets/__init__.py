"""The rule set registry: each version's rule code and config, by version name.
`plumb.risk.rule-set` (Settings.rule_set) names the live version; replay loads the
version named in the log entry.

A released version is frozen. `fingerprint` hashes a version's module and config;
`manifest.json` holds the fingerprint of each released version, and a test compares
them, so editing a released version fails CI. To release a new version: add its
module, register it here, and add it to RELEASED and the manifest (`python -m
risk.rule_sets.manifest` prints the manifest)."""

import hashlib
import json
from dataclasses import dataclass
from pathlib import Path

from risk import rules
from risk.rule_sets import rules_v1, rules_v2, rules_v3, rules_v4

MANIFEST = Path(__file__).with_name("manifest.json")


@dataclass(frozen=True)
class RuleSet:
    version: str
    rules: list[rules.Rule]
    config: dict


REGISTRY: dict[str, RuleSet] = {
    "rules-v1": RuleSet("rules-v1", rules_v1.RULES, rules_v1.CONFIG),
    "rules-v2": RuleSet("rules-v2", rules_v2.RULES, rules_v2.CONFIG),
    "rules-v3": RuleSet("rules-v3", rules_v3.RULES, rules_v3.CONFIG),
    "rules-v4": RuleSet("rules-v4", rules_v4.RULES, rules_v4.CONFIG),
}

RELEASED = ("rules-v1", "rules-v2", "rules-v3", "rules-v4")


class UnknownRuleSet(KeyError):
    pass


def get(version: str) -> RuleSet:
    try:
        return REGISTRY[version]
    except KeyError:
        raise UnknownRuleSet(version) from None


def evaluate(version: str, snapshot: dict) -> rules.RuleSetResult:
    return rules.evaluate(get(version).rules, snapshot)


def module_path(version: str) -> Path:
    return Path(__file__).with_name(version.replace("-", "_") + ".py")


def fingerprint(version: str) -> str:
    """SHA-256 of the version's rule module (line endings normalised) and its config."""
    source = module_path(version).read_bytes().replace(b"\r\n", b"\n")
    config = json.dumps(get(version).config, sort_keys=True, separators=(",", ":")).encode()
    return hashlib.sha256(source + b"\0" + config).hexdigest()
