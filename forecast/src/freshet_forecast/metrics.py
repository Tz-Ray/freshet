"""Hydrological skill scores for one basin at a time. Days without a reading are ignored."""

import numpy as np

PEAK_SHARE = 0.02


def _paired(simulated: np.ndarray, observed: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
    known = np.isfinite(observed)
    return simulated[known], observed[known]


def nse(simulated: np.ndarray, observed: np.ndarray) -> float:
    """Nash-Sutcliffe efficiency: 1 is perfect, 0 is no better than always guessing the observed mean."""
    s, o = _paired(simulated, observed)
    return float(1 - ((s - o) ** 2).sum() / ((o - o.mean()) ** 2).sum())


def kge(simulated: np.ndarray, observed: np.ndarray) -> float:
    """Kling-Gupta efficiency (2009): correlation, spread and volume combined. The mean flow scores -0.41."""
    s, o = _paired(simulated, observed)
    r = np.corrcoef(s, o)[0, 1] if s.std() > 0 else 0.0
    return float(1 - np.sqrt((r - 1) ** 2 + (s.std() / o.std() - 1) ** 2 + (s.mean() / o.mean() - 1) ** 2))


def peak_bias(simulated: np.ndarray, observed: np.ndarray) -> float:
    """Percent error in the volume of the highest 2% of daily flows, each series ranked on its own."""
    s, o = _paired(simulated, observed)
    n = max(1, round(PEAK_SHARE * len(o)))
    top_s, top_o = np.sort(s)[-n:].sum(), np.sort(o)[-n:].sum()
    return float(100 * (top_s - top_o) / top_o)


SCORES = {"nse": nse, "kge": kge, "peak_bias": peak_bias}


def score_basins(simulated: np.ndarray, observed: np.ndarray) -> dict[str, np.ndarray]:
    return {name: np.array([f(s, o) for s, o in zip(simulated, observed, strict=True)]) for name, f in SCORES.items()}


def quartiles(values: np.ndarray) -> list[float]:
    return [round(float(q), 3) for q in np.percentile(values, [25, 50, 75])]


def median_difference(a: np.ndarray, b: np.ndarray, draws: int = 10_000) -> list[float]:
    """Median of a - b over basins, with a 95% bootstrap interval from resampling basins."""
    d = a - b
    picks = np.random.default_rng(0).integers(len(d), size=(draws, len(d)))
    low, high = np.percentile(np.median(d[picks], axis=1), [2.5, 97.5])
    return [round(float(v), 3) for v in (np.median(d), low, high)]
