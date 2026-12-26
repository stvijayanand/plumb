"""The `risk` command: `risk consume` runs the features consumer, `risk redrive`
applies the events it parked once the cause is fixed."""

import argparse
import asyncio
import logging
import sys

from risk import consumer
from risk.config import Settings


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="risk")
    parser.add_argument("command", choices=["consume", "redrive"])
    args = parser.parse_args(argv)
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s %(message)s")
    settings = Settings.from_env()
    if args.command == "consume":
        consumer.FeaturesConsumer(settings).run()
        return 0
    applied, still_parked = asyncio.run(consumer.redrive(settings))
    print(f"redrive: applied {applied}, still parked {still_parked}")
    return 1 if still_parked else 0


if __name__ == "__main__":
    sys.exit(main())
