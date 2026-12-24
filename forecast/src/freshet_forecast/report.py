"""Turn an evaluation into the README tables and two figures."""

import json
from pathlib import Path

import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt
import numpy as np

from .dataset import Period
from .fetch import DAYS

START, END = "<!-- results:start -->", "<!-- results:end -->"

COLOURS = {"network": "#257de0", "bucket": "#f47230", "ridge": "#00b894", "climatology": "#8a8a8a"}
INK, MUTED, GRID = "#191919", "#666666", "#e6e6e6"

LABELS = {
    "known": {
        "network": "LSTM, mean of {n} seeds",
        "bucket": "Bucket model, mean of {n} calibrations",
        "ridge": "Ridge regression per basin",
        "climatology": "Average year",
    },
    "unseen": {
        "network": "LSTM, mean of {n} seeds",
        "bucket": "Bucket model, mean over the five nearest gauges' parameters",
        "ridge": "Ridge regression, all basins pooled",
        "climatology": "Average year of the nearest gauge",
    },
}
TITLES = {
    "known": "Known gauges, later years",
    "unseen": "Gauges never seen in training, later years",
}


def _spread(q: list[float], digits: int = 2) -> str:
    return f"**{q[1]:.{digits}f}** ({q[0]:.{digits}f} to {q[2]:.{digits}f})"


def tables(result: dict) -> str:
    n = result["basins"]
    out = []
    for name, experiment in result["experiments"].items():
        out += [
            f"**{TITLES[name]}** ({n} basins, {result['period']['start']} to {result['period']['end']})",
            "",
            "| Method | NSE | KGE | Peak-flow bias, % | Basins where it beats the LSTM (NSE / KGE) | LSTM's NSE lead |",
            "|---|---|---|---|---|---|",
        ]
        for method, s in experiment["methods"].items():
            wins = s.get("basins_beating_network")
            cells = [
                LABELS[name][method].format(n=s["runs"]),
                _spread(s["nse"]),
                _spread(s["kge"]),
                _spread(s["peak_bias"], 0),
                f"{wins['nse']} / {wins['kge']}" if wins else "",
                "{:.2f} ({:.2f} to {:.2f})".format(*s["network_nse_minus_this"]) if wins else "",
            ]
            out.append("| " + " | ".join(cells) + " |")
        runs = experiment["methods"]["network"]["median_nse_of_each_run"]
        out += ["", f"Single LSTM seeds: median NSE {min(runs):.2f} to {max(runs):.2f}.", ""]
    out += [
        "Scores show the **median** over basins and, in brackets, the lower and upper quartile. The lead is the median",
        "over basins of the LSTM's NSE minus the method's, with a 95% bootstrap interval from resampling basins.",
        "",
        "Median NSE by climate. The last column is the median over those basins of the LSTM's NSE minus the bucket",
        "model's, and how often the LSTM is the better of the two:",
        "",
        "| | Basins | " + " | ".join(("LSTM", "Bucket", "Ridge", "Average year", "Lead over the bucket model")) + " |",
        "|---|---|---|---|---|---|---|",
    ]
    for name, experiment in result["experiments"].items():
        for group, row in experiment["by_climate"].items():
            scores = " | ".join(f"{v:.2f}" for v in row["median_nse"].values())
            leads = [b[name]["network"][0] - b[name]["bucket"][0] for b in result["per_basin"] if b["group"] == group]
            lead = round(float(np.median(leads)), 2) + 0.0  # without the sign of a zero
            better = sum(x > 0 for x in leads)
            out.append(f"| {name}, {group} | {row['basins']} | {scores} | {lead:.2f} ({better} of {row['basins']}) |")
    return "\n".join(out)


def update_readme(readme: Path, result: dict) -> None:
    before, rest = readme.read_text().split(START)
    after = rest.split(END)[1]
    readme.write_text(f"{before}{START}\n{tables(result)}\n{END}{after}")


def _style(ax) -> None:
    ax.spines[["top", "right"]].set_visible(False)
    ax.spines[["left", "bottom"]].set_color(GRID)
    ax.tick_params(colors=MUTED, labelsize=8, length=0)
    ax.grid(color=GRID, linewidth=0.6)
    ax.set_axisbelow(True)


def plot_skill(figures: dict, path: Path) -> None:
    """Share of basins that reach each NSE, one line per method."""
    fig, axes = plt.subplots(1, 2, figsize=(8.4, 3.4), sharey=True, layout="constrained")
    names = {"network": "LSTM", "bucket": "Bucket model", "ridge": "Ridge regression", "climatology": "Average year"}
    for ax, (name, data) in zip(axes, figures.items(), strict=True):
        for method, scores in data["scores"].items():
            nse = np.sort(scores["nse"])[::-1]
            share = np.arange(1, len(nse) + 1) / len(nse) * 100
            style = "--" if method == "climatology" else "-"
            ax.step(nse, share, where="post", color=COLOURS[method], lw=2, ls=style, label=names[method])
        ax.set_xlim(-0.5, 1)
        ax.set_ylim(0, 100)
        ax.set_title(TITLES[name], fontsize=9.5, color=INK, loc="left")
        ax.set_xlabel("Nash-Sutcliffe efficiency (1 is perfect)", fontsize=8.5, color=MUTED)
        _style(ax)
    axes[0].set_ylabel("Basins scoring at least this, %", fontsize=8.5, color=MUTED)
    axes[0].legend(frameon=False, fontsize=8, labelcolor=INK, loc="lower left")
    fig.savefig(path, dpi=130)
    plt.close(fig)


def plot_hydrographs(evaluation: dict, period: Period, path: Path) -> None:
    """The last year of the period at the basins ranked best, median and worst by the LSTM's NSE."""
    data, basins = evaluation["figures"]["known"], evaluation["basins"]
    nse = data["scores"]["network"]["nse"]
    order = np.argsort(nse)[::-1]
    picks = {"Best": order[0], "Median": order[len(order) // 2], "Worst": order[-1]}
    fig, axes = plt.subplots(3, 1, figsize=(8.4, 6.0), sharex=True, layout="constrained")
    days = DAYS[period.days][-366:]
    for ax, (rank, i) in zip(axes, picks.items(), strict=True):
        ax.plot(days, evaluation["observed"][i, -366:], color=INK, lw=1.3, label="Measured")
        for method, label in (("network", "LSTM"), ("bucket", "Bucket model")):
            ax.plot(days, data["ensemble"][method][i, -366:], color=COLOURS[method], lw=1.3, label=label)
        title = f"{rank} for the LSTM: {basins.names[i]} (NSE over the whole period {nse[i]:.2f})"
        ax.set_title(title, fontsize=9, color=INK, loc="left")
        ax.set_ylim(bottom=0)
        _style(ax)
    axes[1].set_ylabel("Flow, mm/day over the basin", fontsize=8.5, color=MUTED)
    axes[0].legend(frameon=False, fontsize=8, labelcolor=INK, ncols=3, loc="upper left")
    fig.savefig(path, dpi=130)
    plt.close(fig)


def write(evaluation: dict, period: Period, results: Path, readme: Path | None) -> None:
    results.joinpath("metrics.json").write_text(json.dumps(evaluation["result"], indent=1) + "\n")
    plot_skill(evaluation["figures"], results / "skill.png")
    plot_hydrographs(evaluation, period, results / "hydrographs.png")
    if readme:
        update_readme(readme, evaluation["result"])
