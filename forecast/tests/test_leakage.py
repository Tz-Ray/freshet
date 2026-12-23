"""Fit every model on two copies of the data that differ only after the validation period. Nothing may change."""

from dataclasses import replace

import numpy as np
import pytest

from freshet_forecast import baselines, bucket, network
from freshet_forecast.dataset import TEST, VALIDATION

TINY = network.Config(hidden=4, epochs=1, batch=32)


@pytest.fixture(scope="module")
def pair(basins):
    rng = np.random.default_rng(1)
    weather, flow = basins.weather.copy(), basins.flow.copy()
    weather[:, TEST.days] += rng.normal(0, 50, weather[:, TEST.days].shape)
    flow[:, TEST.days] = rng.random(flow[:, TEST.days].shape) * 1000
    return basins, replace(basins, weather=weather, flow=flow)


def test_network_is_identical(pair):
    a, b = (network.fit(x, TINY, seed=0, log=lambda _: None) for x in pair)
    assert a.history == b.history
    for key, value in a.model.state_dict().items():
        assert value.equal(b.model.state_dict()[key])


def test_bucket_is_identical(pair):
    a, b = (bucket.calibrate(x, seed=0, generations=1, population=4)[0] for x in pair)
    np.testing.assert_array_equal(a, b)


def test_ridge_and_average_year_are_identical_before_the_test_period(pair):
    before = slice(0, TEST.days.start)
    for predict in (
        lambda x: baselines.ridge_per_basin(x, x),
        lambda x: baselines.ridge_regional(x, x),
        lambda x: baselines.climatology(x, x.flow.shape[1]),
    ):
        a, b = (predict(x)[:, before] for x in pair)
        np.testing.assert_array_equal(a, b)


def test_predictions_do_not_use_observed_flow_or_later_weather(pair):
    basins = pair[0]
    trained = network.fit(basins.until(VALIDATION), TINY, seed=0, log=lambda _: None)
    before = network.predict(trained, basins, VALIDATION)
    blind = replace(basins, flow=np.full_like(basins.flow, np.nan))
    np.testing.assert_array_equal(before, network.predict(trained, blind, VALIDATION))
    later = basins.weather.copy()
    day = VALIDATION.days.start + 40
    later[:, day + 1 :] = 0
    after = network.predict(trained, replace(basins, weather=later), VALIDATION)
    np.testing.assert_allclose(before[:, :41], after[:, :41], atol=1e-6)
    assert not np.allclose(before[:, 41:95], after[:, 41:95])
