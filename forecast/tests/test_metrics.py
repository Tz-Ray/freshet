import numpy as np
import pytest

from freshet_forecast.metrics import kge, median_difference, nse, peak_bias

OBSERVED = np.array([1.0, 2.0, 3.0, 4.0])


def test_nse_by_hand():
    # Squared errors 0, 1, 0, 1 against a spread of 2.25 + 0.25 + 0.25 + 2.25 = 5.
    assert nse(np.array([1.0, 3.0, 3.0, 5.0]), OBSERVED) == pytest.approx(1 - 2 / 5)
    assert nse(OBSERVED, OBSERVED) == 1
    assert nse(np.full(4, 2.5), OBSERVED) == 0


def test_kge_by_hand():
    # Doubling the flow keeps correlation 1 and doubles both spread and mean: 1 - sqrt(0 + 1 + 1).
    assert kge(2 * OBSERVED, OBSERVED) == pytest.approx(1 - np.sqrt(2))
    assert kge(OBSERVED, OBSERVED) == pytest.approx(1)
    # A constant at the observed mean: correlation 0, spread 0, mean right.
    assert kge(np.full(4, 2.5), OBSERVED) == pytest.approx(1 - np.sqrt(2))


def test_peak_bias_by_hand():
    observed = np.arange(1.0, 101.0)  # top 2% is 99 + 100
    simulated = np.where(observed >= 99, observed / 2, observed)  # the two highest left are 97 and 98
    assert peak_bias(simulated, observed) == pytest.approx(100 * (97 + 98 - 199) / 199)


def test_missing_readings_are_ignored():
    observed = np.append(OBSERVED, np.nan)
    simulated = np.array([1.0, 3.0, 3.0, 5.0, 1000.0])
    assert nse(simulated, observed) == pytest.approx(0.6)
    assert kge(np.append(2 * OBSERVED, 7.0), observed) == pytest.approx(1 - np.sqrt(2))
    assert np.isfinite(peak_bias(simulated, observed))


def test_median_difference_brackets_the_median():
    a = np.linspace(0, 1, 41)
    middle, low, high = median_difference(a, np.zeros(41))
    assert middle == 0.5
    assert low < 0.5 < high
