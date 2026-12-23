import os

# Small arrays: threads cost more than they save, most of all on a busy machine.
os.environ.setdefault("OPENBLAS_NUM_THREADS", "1")

import numpy as np
import pytest
import torch

from freshet_forecast.dataset import Basins
from freshet_forecast.fetch import DAYS

torch.set_num_threads(1)


def synthetic_basins(n: int = 3, seed: int = 0) -> Basins:
    """Seasonal weather, and flow that is a leaky store of the rain. Covers the full 1980-2020 calendar."""
    rng = np.random.default_rng(seed)
    t = len(DAYS)
    season = np.sin(2 * np.pi * (np.arange(t) - 100) / 365.25)
    rain = rng.gamma(0.4, 8.0, (n, t)) * (rng.random((n, t)) < 0.5)
    warm = 10 + 12 * season + rng.normal(0, 3, (n, t))
    weather = np.stack(
        [rain, warm + 5, warm - 5, 250 + 100 * season + rng.normal(0, 20, (n, t)), 900 + 50 * warm, rain * 0 + 43200],
        axis=2,
    )
    weather[..., 5] += 10000 * season
    flow = np.zeros((n, t))
    store = np.zeros(n)
    for day in range(t):
        store += rain[:, day] * 0.5
        flow[:, day] = 0.15 * store
        store -= flow[:, day]
    index = np.arange(n)
    return Basins(
        sites=np.array([f"{i:08d}" for i in index]),
        names=np.array([f"Synthetic {i}" for i in index]),
        regions=np.array(["Nowhere"] * n),
        latitude=35.0 + 5 * index,
        longitude=-80.0 - 10 * index,
        area_km2=100.0 * (index + 1),
        elevation=200.0 * (index + 1),
        weather=weather,
        flow=flow,
    )


@pytest.fixture(scope="session")
def basins() -> Basins:
    return synthetic_basins()
