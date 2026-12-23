"""Two baselines with no memory of their own: the average year, and ridge regression on lagged weather."""

from dataclasses import dataclass

import numpy as np

from .dataset import (
    TRAIN,
    VALIDATION,
    Basins,
    Period,
    day_of_year,
    mean_temperature,
    static_attributes,
    training_flow_std,
)
from .fetch import WEATHER

SMOOTHING_DAYS = (1, 15, 31)
PENALTIES = tuple(10.0**e for e in range(-1, 7))


def day_means(flow: np.ndarray, period: Period, smoothing: int) -> np.ndarray:
    """Mean flow for each day of the year (basin, 365), smoothed with a centred window that wraps at New Year."""
    day = (day_of_year(flow.shape[1]) - 1)[period.days] % 365
    flow = flow[:, period.days]
    known = np.isfinite(flow)
    total, count = np.zeros((len(flow), 365)), np.zeros((len(flow), 365))
    np.add.at(total.T, day, np.where(known, flow, 0).T)
    np.add.at(count.T, day, known.T)
    window = np.arange(smoothing) - smoothing // 2
    around = (np.arange(365)[:, None] + window) % 365
    return total[:, around].sum(2) / count[:, around].sum(2)


def climatology(train: Basins, days: int) -> np.ndarray:
    """The average year repeated over `days` days. The smoothing window is chosen per basin on validation days."""
    options = np.stack([day_means(train.flow, TRAIN, w) for w in SMOOTHING_DAYS])
    fitted = options[:, :, (day_of_year(train.flow.shape[1]) - 1) % 365]
    error = np.nanmean((fitted - train.flow)[..., VALIDATION.days] ** 2, axis=2)
    best = options[error.argmin(0), np.arange(len(train))]
    return best[:, (day_of_year(days) - 1) % 365]


def lagged_features(weather: np.ndarray) -> np.ndarray:
    """Causal features (day, feature) for one basin's weather (day, variable)."""
    rain = weather[:, WEATHER.index("prcp")]
    warmth = mean_temperature(weather)
    snow = np.where(warmth < 0, rain, 0)

    def lag(x: np.ndarray, n: int) -> np.ndarray:
        return np.concatenate([np.full(n, x[0]), x[: len(x) - n]])

    def trailing(x: np.ndarray, n: int) -> np.ndarray:
        total = np.cumsum(np.concatenate([[0.0], x]))
        end = np.arange(1, len(x) + 1)
        start = np.maximum(end - n, 0)
        return (total[end] - total[start]) / (end - start)

    season = 2 * np.pi * day_of_year(len(weather)) / 365.25
    return np.stack(
        [lag(rain, n) for n in range(10)]
        + [trailing(rain, n) for n in (15, 30, 60, 120, 270)]
        + [trailing(snow, n) for n in (30, 120, 270)]
        + [lag(warmth, n) for n in range(3)]
        + [trailing(warmth, n) for n in (7, 30, 90)]
        + [trailing(weather[:, WEATHER.index(v)], n) for v in ("srad", "vp") for n in (1, 30)]
        + [np.sin(season), np.cos(season), np.sin(2 * season), np.cos(2 * season)],
        axis=1,
    )


@dataclass(frozen=True)
class Ridge:
    mean: np.ndarray
    std: np.ndarray
    offset: float
    weights: np.ndarray
    penalty: float

    def predict(self, x: np.ndarray) -> np.ndarray:
        return np.maximum((x - self.mean) / self.std @ self.weights + self.offset, 0)


def fit_ridge(x: np.ndarray, y: np.ndarray, w: np.ndarray, x_val: np.ndarray, y_val: np.ndarray, w_val: np.ndarray):
    """Weighted ridge regression. Rows with unknown `y` are ignored; the penalty with least validation error wins."""
    keep, keep_val = np.isfinite(y), np.isfinite(y_val)
    x, y, w, x_val, y_val, w_val = x[keep], y[keep], w[keep], x_val[keep_val], y_val[keep_val], w_val[keep_val]
    mean, std = x.mean(0), x.std(0) + 1e-9
    z = (x - mean) / std
    # The offset is the weighted mean, so centre on weighted means for the solve.
    centre, offset = np.average(z, axis=0, weights=w), np.average(y, weights=w)
    zc = z - centre
    gram, moment = zc.T @ (zc * w[:, None]), zc.T @ (w * (y - offset))
    fits = []
    for penalty in PENALTIES:
        weights = np.linalg.solve(gram + penalty * w.mean() * np.eye(len(gram)), moment)
        model = Ridge(mean, std, float(offset - centre @ weights), weights, penalty)
        fits.append((float(np.average((model.predict(x_val) - y_val) ** 2, weights=w_val)), model))
    return min(fits, key=lambda f: f[0])[1]


def ridge_per_basin(train: Basins, full: Basins) -> np.ndarray:
    """Fit one regression per basin on `train`, predict every day of `full` (same basins)."""
    out = np.empty(full.flow.shape)
    for i in range(len(train)):
        x, flow = lagged_features(train.weather[i]), train.flow[i]
        parts = [(x[p.days], flow[p.days], np.ones(p.days.stop - p.days.start)) for p in (TRAIN, VALIDATION)]
        out[i] = fit_ridge(*parts[0], *parts[1]).predict(lagged_features(full.weather[i]))
    return out


def regional_features(basins: Basins) -> np.ndarray:
    """Lagged weather, attributes, and weather scaled by aridity, snow and wetness: (basin, day, feature)."""
    static = static_attributes(basins)
    lagged = np.stack([lagged_features(w) for w in basins.weather])
    constant = np.broadcast_to(static[:, None], (*lagged.shape[:2], static.shape[1]))
    crossed = [lagged * static[:, None, [i]] for i in (3, 5, 6)]
    return np.concatenate([lagged, constant, *crossed], axis=2)


def ridge_regional(train: Basins, targets: Basins) -> np.ndarray:
    """Fit one regression on all `train` basins, weighted like the network's loss, and predict unseen `targets`."""
    x = regional_features(train)
    weight = 1 / (training_flow_std(train) + 0.1) ** 2
    parts = []
    for period in (TRAIN, VALIDATION):
        block = x[:, period.days]
        parts += [
            block.reshape(-1, x.shape[2]),
            train.flow[:, period.days].ravel(),
            np.repeat(weight, block.shape[1]),
        ]
    model = fit_ridge(*parts)
    return np.stack([model.predict(row) for row in regional_features(targets)])


def nearest(targets: Basins, donors: Basins, count: int) -> np.ndarray:
    """Indices (target, count) of the closest donor gauges, nearest first, by great-circle distance."""
    a, b = np.radians([targets.latitude, targets.longitude]), np.radians([donors.latitude, donors.longitude])
    cosine = np.sin(a[0])[:, None] * np.sin(b[0]) + np.cos(a[0])[:, None] * np.cos(b[0]) * np.cos(a[1][:, None] - b[1])
    return np.argsort(-cosine, axis=1)[:, :count]
