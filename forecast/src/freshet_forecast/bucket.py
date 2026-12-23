"""A small conceptual rainfall-runoff model in the HBV family, calibrated per basin by differential evolution.

Snow melts by degree-days, a soil store decides how much water becomes runoff, and two draining stores plus a
triangular delay shape the hydrograph. Arrays broadcast, so many basins and many parameter sets run in one pass.
"""

from dataclasses import dataclass

import numpy as np

from .dataset import TRAIN, Basins, Period, evaporative_demand, mean_temperature
from .fetch import WEATHER

BOUNDS = {
    "rain_factor": (0.5, 3.0),  # corrects a single pixel towards the basin average
    "snow_temperature": (-3.0, 5.0),
    "melt_rate": (0.5, 8.0),
    "soil_capacity": (20.0, 800.0),
    "soil_shape": (0.5, 6.0),
    "stress_point": (0.3, 1.0),
    "percolation": (0.0, 8.0),
    "quick_threshold": (0.0, 100.0),
    "quick_rate": (0.1, 0.9),
    "middle_rate": (0.01, 0.4),
    "slow_rate": (0.0005, 0.1),
    "delay": (1.0, 7.0),
}
LOW, HIGH = np.array(list(BOUNDS.values())).T
MAX_DELAY = 7


@dataclass(frozen=True)
class Run:
    flow: np.ndarray
    evaporation: np.ndarray
    runoff: np.ndarray
    stored: np.ndarray


def delay_weights(delay: np.ndarray) -> np.ndarray:
    """Share of a day's runoff leaving 0, 1, 2... days later: a triangle of base `delay` days. Sums to one."""
    edges = np.minimum(np.arange(MAX_DELAY + 1) / delay[..., None], 1)
    cumulative = np.where(edges < 0.5, 2 * edges**2, 1 - 2 * (1 - edges) ** 2)
    return np.diff(cumulative, axis=-1)


def simulate(rain: np.ndarray, temperature: np.ndarray, demand: np.ndarray, parameters: np.ndarray) -> Run:
    """Forcing is shaped (day, ...) and parameters (..., 12). `stored` is the water left in all stores at the end."""
    p = dict(zip(BOUNDS, np.moveaxis(parameters, -1, 0), strict=True))
    shape = np.broadcast_shapes(rain.shape[1:], parameters.shape[:-1])
    snow, upper, lower = np.zeros(shape), np.zeros(shape), np.zeros(shape)
    soil = np.broadcast_to(0.5 * p["soil_capacity"], shape).copy()
    evaporation, runoff = np.empty((len(rain), *shape)), np.empty((len(rain), *shape))
    stress = p["stress_point"] * p["soil_capacity"]
    for t in range(len(rain)):
        water = rain[t] * p["rain_factor"]
        warmth = temperature[t] - p["snow_temperature"]
        snow += np.where(warmth < 0, water, 0)
        melt = np.minimum(snow, p["melt_rate"] * np.maximum(warmth, 0))
        snow -= melt
        water = np.where(warmth < 0, 0, water) + melt

        recharge = water * (soil / p["soil_capacity"]) ** p["soil_shape"]
        soil += water - recharge
        spill = np.maximum(soil - p["soil_capacity"], 0)
        soil -= spill
        evaporated = np.minimum(demand[t] * np.minimum(soil / stress, 1), soil)
        soil -= evaporated

        upper += recharge + spill
        down = np.minimum(p["percolation"], upper)
        upper -= down
        lower += down
        quick = p["quick_rate"] * np.maximum(upper - p["quick_threshold"], 0)
        upper -= quick
        middle = p["middle_rate"] * upper
        upper -= middle
        slow = p["slow_rate"] * lower
        lower -= slow
        evaporation[t], runoff[t] = evaporated, quick + middle + slow

    flow = np.zeros_like(runoff)
    weights = delay_weights(p["delay"])
    for lag in range(MAX_DELAY):
        flow[lag:] += runoff[: len(runoff) - lag] * weights[..., lag]
    return Run(flow, evaporation, runoff, snow + soil + upper + lower)


def forcing(basins: Basins) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
    rain = basins.weather[..., WEATHER.index("prcp")]
    demand = evaporative_demand(basins.weather, basins.latitude)
    return rain.T, mean_temperature(basins.weather).T, demand.T


def predict(basins: Basins, parameters: np.ndarray) -> np.ndarray:
    """Flow shaped (basin, day) for one parameter row per basin."""
    return simulate(*forcing(basins), parameters).flow.T


def predict_from_donors(basins: Basins, parameters: np.ndarray) -> np.ndarray:
    """Flow shaped (basin, day): the mean of runs with each donor's parameters, given as (basin, donor, 12)."""
    drive = [f[..., None] for f in forcing(basins)]
    return simulate(*drive, parameters).flow.mean(2).T


def calibrate(
    basins: Basins, seed: int, generations: int = 300, population: int = 48, period: Period = TRAIN
) -> tuple[np.ndarray, np.ndarray]:
    """Parameters (basin, 12) minimising squared error over `period`, and the NSE each reaches there."""
    rng = np.random.default_rng(seed)
    n, k = len(basins), len(BOUNDS)
    drive = [f[: period.days.stop, :, None] for f in forcing(basins)]
    observed = basins.flow[:, period.days].T[:, :, None]
    known = np.isfinite(observed)
    observed = np.where(known, observed, 0)
    mean = observed.sum(0) / known.sum(0)
    spread = (known * (observed - mean) ** 2).sum(0)

    def misfit(unit: np.ndarray) -> np.ndarray:
        flow = simulate(*drive, LOW + unit * (HIGH - LOW)).flow[period.days]
        return (known * (flow - observed) ** 2).sum(0) / spread

    points = rng.random((n, population, k))
    cost = misfit(points)
    rows = np.arange(n)[:, None]
    for _ in range(generations):
        best = points[np.arange(n), cost.argmin(1)][:, None]
        a, b = (rng.integers(population, size=(n, population)) for _ in range(2))
        scale = rng.uniform(0.4, 0.9, (n, population, 1))
        # "current-to-best" mutation, then binomial crossover with at least one mutated coordinate.
        mutant = points + scale * (best - points) + scale * (points[rows, a] - points[rows, b])
        cross = rng.random((n, population, k)) < 0.8
        cross |= np.arange(k) == rng.integers(k, size=(n, population, 1))
        trial = np.where(cross, mutant, points)
        trial = np.where((trial < 0) | (trial > 1), rng.random(trial.shape), trial)
        trial_cost = misfit(trial)
        better = trial_cost <= cost
        points, cost = np.where(better[..., None], trial, points), np.where(better, trial_cost, cost)
    winner = cost.argmin(1)
    return LOW + points[np.arange(n), winner] * (HIGH - LOW), 1 - cost[np.arange(n), winner]
