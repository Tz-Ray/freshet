from dataclasses import replace

import numpy as np

from freshet_forecast.dataset import (
    BLOCK,
    TEST,
    TRAIN,
    VALIDATION,
    WARMUP,
    WINDOW,
    Scaling,
    covering_starts,
    training_flow_std,
    training_starts,
)
from freshet_forecast.fetch import DAYS


def test_periods_are_adjacent_and_ordered():
    assert TRAIN.days.stop == VALIDATION.days.start
    assert VALIDATION.days.stop == TEST.days.start
    assert TEST.days.stop == len(DAYS)
    assert str(DAYS[TRAIN.days][0]) == "1980-10-01"
    assert str(DAYS[TEST.days][-1]) == "2020-09-30"


def test_training_windows_stay_inside_training():
    for phase in range(BLOCK):
        starts = training_starts(TRAIN, phase)
        assert starts[0] >= 0
        assert starts[0] + WARMUP == TRAIN.days.start + phase
        assert starts[-1] + WINDOW <= TRAIN.days.stop
        assert starts[-1] + WINDOW > TRAIN.days.stop - BLOCK


def test_scoring_windows_cover_every_day_once_or_more():
    for period in (VALIDATION, TEST):
        targets = covering_starts(period)[:, None] + np.arange(WARMUP, WINDOW)
        assert np.unique(targets).tolist() == list(range(period.days.start, period.days.stop))


def test_until_removes_the_future(basins):
    cut = basins.until(VALIDATION)
    assert cut.weather.shape[1] == cut.flow.shape[1] == TEST.days.start


def test_scaling_ignores_everything_after_training(basins):
    weather, flow = basins.weather.copy(), basins.flow.copy()
    weather[:, VALIDATION.days.start :] = 1e6
    flow[:, VALIDATION.days.start :] = -1e6
    changed = replace(basins, weather=weather, flow=flow)
    before, after = Scaling.learn(basins), Scaling.learn(changed)
    for key, value in before.__dict__.items():
        np.testing.assert_array_equal(value, after.__dict__[key])
    np.testing.assert_array_equal(training_flow_std(basins), training_flow_std(changed))
    np.testing.assert_array_equal(before.inputs(basins)[1], after.inputs(changed)[1])
