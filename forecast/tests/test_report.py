import json
from pathlib import Path

from freshet_forecast.report import END, START, tables

ROOT = Path(__file__).resolve().parents[1]


def test_the_readme_shows_the_recorded_results():
    result = json.loads((ROOT / "results" / "metrics.json").read_text())
    shown = (ROOT / "README.md").read_text().split(START)[1].split(END)[0]
    assert shown.strip() == tables(result)
