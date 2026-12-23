import argparse
import os
from pathlib import Path

from . import experiment, report
from .dataset import PERIODS, build
from .fetch import fetch_all


def main() -> None:
    parser = argparse.ArgumentParser(prog="freshet-forecast", description="Daily river flow from weather.")
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("fetch", help="download the records and screen the gauges")
    for name, text in (("tune", "choose the network's size on validation years"), ("train", "fit every model")):
        command = commands.add_parser(name, help=text)
        command.add_argument("--jobs", type=int, default=max(1, (os.cpu_count() or 2) - 2), help="processes to run")
    command = commands.add_parser("evaluate", help="score every model and rewrite the results")
    command.add_argument("--period", choices=("validation", "test"), default="test")
    command.add_argument("--out", type=Path, help="write results here and leave the README alone")
    args = parser.parse_args()

    if args.command == "fetch":
        fetch_all(experiment.RAW)
        experiment.RESULTS.mkdir(exist_ok=True)
        basins = build(experiment.RAW, experiment.PACKED, experiment.RESULTS / "gauges.csv")
        print(f"kept {len(basins)} gauges; see {experiment.RESULTS / 'gauges.csv'}")
    elif args.command == "tune":
        experiment.tune(args.jobs)
    elif args.command == "train":
        experiment.train(args.jobs)
    else:
        if args.period != "test" and args.out is None:
            parser.error("only test-period results belong in the README; give --out for any other period")
        evaluation = experiment.evaluate(PERIODS[args.period])
        out = args.out or experiment.RESULTS
        out.mkdir(parents=True, exist_ok=True)
        report.write(evaluation, PERIODS[args.period], out, experiment.ROOT / "README.md" if not args.out else None)
        print(report.tables(evaluation["result"]))
