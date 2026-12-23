from dataclasses import replace

import numpy as np
import pytest
import torch
from conftest import synthetic_basins

from freshet_forecast import baselines, bucket, network
from freshet_forecast.dataset import TRAIN, WARMUP, WINDOW, Period, Scaling
from freshet_forecast.metrics import nse


def test_bucket_conserves_water():
    rng = np.random.default_rng(0)
    days, sets = 1500, 200
    rain = rng.gamma(0.4, 8.0, (days, 1))
    rain[-bucket.MAX_DELAY :] = 0
    temperature = 5 + 15 * np.sin(np.arange(days) * 2 * np.pi / 365)[:, None]
    demand = np.maximum(temperature, 0) / 6
    parameters = bucket.LOW + rng.random((sets, len(bucket.BOUNDS))) * (bucket.HIGH - bucket.LOW)
    run = bucket.simulate(rain, temperature, demand, parameters)
    initial_soil = 0.5 * parameters[:, 3]
    water_in = rain.sum() * parameters[:, 0] + initial_soil
    np.testing.assert_allclose(run.runoff.sum(0) + run.evaporation.sum(0) + run.stored, water_in, rtol=1e-10)
    assert (run.runoff >= 0).all()
    assert (run.evaporation >= 0).all()
    assert (run.stored >= 0).all()


def test_delay_moves_water_without_losing_any():
    weights = bucket.delay_weights(np.array([1.0, 2.5, 7.0]))
    np.testing.assert_allclose(weights.sum(1), 1)
    assert (weights >= 0).all()
    np.testing.assert_allclose(weights[0], [1, 0, 0, 0, 0, 0, 0], atol=1e-12)


def test_calibration_recovers_a_bucket_shaped_river(basins):
    three_years = Period("short", "1980-10-01", "1983-09-30")
    _, skill = bucket.calibrate(basins, seed=0, generations=40, population=24, period=three_years)
    assert skill.min() > 0.8, skill


def test_features_look_backwards_only():
    weather = synthetic_basins(1).weather[0, :1000]
    changed = weather.copy()
    changed[500:] = 0
    a, b = baselines.lagged_features(weather), baselines.lagged_features(changed)
    np.testing.assert_allclose(a[:500], b[:500])
    assert a[600, 0] == weather[600, 0]
    assert a[600, 9] == weather[591, 0]
    assert a[600, 10] == pytest.approx(weather[586:601, 0].mean())


def test_average_year(basins):
    average = baselines.climatology(basins, basins.flow.shape[1])
    assert average.shape == basins.flow.shape
    np.testing.assert_array_equal(average[:, 0], average[:, 366])  # 1 January 1980 and 1981
    plain = baselines.day_means(basins.flow, TRAIN, 1)
    assert plain.mean() == pytest.approx(basins.flow[:, TRAIN.days].mean(), rel=0.01)


def test_nearest_gauge(basins):
    assert baselines.nearest(basins.pick(np.array([0, 2])), basins.pick(np.array([1, 2])), 2).tolist() == [
        [0, 1],
        [1, 0],
    ]


def test_donor_run_is_the_mean_of_single_runs(basins):
    rng = np.random.default_rng(3)
    parameters = bucket.LOW + rng.random((3, 2, len(bucket.BOUNDS))) * (bucket.HIGH - bucket.LOW)
    short = replace(basins, weather=basins.weather[:, :400])
    single = [bucket.predict(short, parameters[:, i]) for i in range(2)]
    np.testing.assert_allclose(bucket.predict_from_donors(short, parameters), np.mean(single, axis=0))


def test_loss_ignores_missing_days_and_weighs_basins_by_spread():
    observed = torch.tensor([[1.0, float("nan")], [10.0, 10.0]])
    predicted = torch.tensor([[2.0, 5.0], [10.0, 20.0]])
    loss = network.nse_loss(predicted, observed, torch.tensor([0.9, 9.9]))
    assert loss.item() == pytest.approx((1 + 0 + 1) / 3)


def test_network_can_overfit_a_tiny_basin():
    """If a small network cannot memorise two windows, the wiring between weather, target and loss is broken."""
    torch.manual_seed(0)
    basins = synthetic_basins(1)
    scaling = Scaling.learn(basins)
    weather, static = scaling.inputs(basins)
    start = np.array([100, 600])
    x = network.windows(weather, static, np.zeros(2, int), start)
    target = basins.flow[0][start[:, None] + np.arange(WARMUP, WINDOW)]
    y = torch.from_numpy(target.astype(np.float32))
    model = network.RainfallRunoff(x.shape[2], 24, 0.0)
    optimiser = torch.optim.Adam(model.parameters(), lr=0.02)
    for _ in range(100):
        loss = network.nse_loss(model(x), y, y.std(1))
        optimiser.zero_grad()
        loss.backward()
        optimiser.step()
    assert nse(model(x).detach().numpy().ravel(), target.ravel()) > 0.95
