from dataclasses import replace

import numpy as np
from conftest import synthetic_basins

from freshet_forecast import bucket, experiment, network
from freshet_forecast.dataset import VALIDATION, Period

ONE_YEAR = Period("short", "1980-10-01", "1981-09-30")


def test_folds_hold_out_each_basin_once():
    held = np.stack([experiment.held_out(23, k) for k in range(experiment.FOLDS)])
    assert (held.sum(0) == 1).all()


def test_flow_of_a_held_out_basin_never_reaches_its_own_prediction(tmp_path, monkeypatch):
    """Run the whole unseen-basin experiment twice, with nonsense flow in fold 0 the second time."""
    monkeypatch.setattr(experiment, "FOLDS", 2)
    monkeypatch.setattr(experiment, "UNSEEN_SEEDS", range(1))
    monkeypatch.setattr(experiment, "BUCKET_SEEDS", range(1))
    config = network.Config(hidden=4, epochs=1, batch=32)

    def run(basins, name):
        folder = tmp_path / name
        folder.mkdir()
        monkeypatch.setattr(experiment, "RUNS", folder)
        monkeypatch.setattr(experiment, "PACKED", folder / "basins.npz")
        np.savez(experiment.PACKED, **basins.__dict__)
        parameters, _ = bucket.calibrate(basins.until(VALIDATION), seed=0, generations=1, population=4, period=ONE_YEAR)
        np.savez(folder / "bucket-seed0.npz", parameters=parameters)
        for fold in range(2):
            experiment._fit_network(experiment.run_name(0, fold), config, 0, fold)
        return experiment.predict_unseen(basins, VALIDATION)

    basins = synthetic_basins(4)
    held = experiment.held_out(4, 0)
    nonsense = basins.flow.copy()
    nonsense[held] = np.random.default_rng(5).random(nonsense[held].shape) * 50
    before, after = run(basins, "before"), run(replace(basins, flow=nonsense), "after")
    for method in before:
        np.testing.assert_array_equal(before[method][0][held], after[method][0][held], err_msg=method)
        assert not np.array_equal(before[method][0][~held], after[method][0][~held]), method
