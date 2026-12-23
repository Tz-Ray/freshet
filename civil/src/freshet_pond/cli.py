import argparse
import sys
from pathlib import Path

from freshet_pond.workbook import write


def main() -> int:
    parser = argparse.ArgumentParser(prog="freshet-pond", description="Write a detention basin design workbook.")
    parser.add_argument("--out", type=Path, default=Path("pond.xlsx"), help="file to write (default: pond.xlsx)")
    out = parser.parse_args().out
    report = write(out)
    if report["status"] != "success":
        print(f"{out}: the formulas did not calculate cleanly: {report}", file=sys.stderr)
        return 1
    print(f"{out}: {report['total_formulas']} formulas, no errors")
    return 0
