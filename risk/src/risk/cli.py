"""The `risk` command: `risk consume` runs the features consumer, `risk shadow` the shadow
scorer, `risk redrive` and `risk shadow-redrive` apply the events each of them parked once the
cause is fixed, and `risk relay` publishes the outbox to Kafka."""

import argparse
import asyncio
import logging
import signal
import sys
import threading

from risk import consumer, shadow
from risk.config import RelaySettings, Settings, ShadowSettings
from risk.relay import Relay


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="risk")
    parser.add_argument(
        "command", choices=["consume", "redrive", "shadow", "shadow-redrive", "relay"]
    )
    args = parser.parse_args(argv)
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s %(message)s")
    if args.command == "relay":
        return _relay()
    if args.command == "shadow":
        shadow.ShadowScorer(ShadowSettings.from_env()).run()
        return 0
    if args.command == "shadow-redrive":
        return _redriven(shadow.redrive(ShadowSettings.from_env()))
    settings = Settings.from_env()
    if args.command == "consume":
        consumer.FeaturesConsumer(settings).run()
        return 0
    return _redriven(consumer.redrive(settings))


def _redriven(redrive) -> int:
    applied, still_parked = asyncio.run(redrive)
    print(f"redrive: applied {applied}, still parked {still_parked}")
    return 1 if still_parked else 0


def _relay() -> int:
    stop = threading.Event()
    # Finish the batch in progress when the container is stopped, rather than resend it.
    signal.signal(signal.SIGTERM, lambda *_: stop.set())
    relay = Relay(RelaySettings.from_env())
    try:
        relay.run(stop)
    finally:
        relay.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
