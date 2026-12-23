"""The two experiments: later years at known gauges, and later years at gauges the models never saw."""

import json
import os
from concurrent.futures import ProcessPoolExecutor
from multiprocessing import get_context
from pathlib import Path

import numpy as np
import torch

from . import baselines, bucket, network
from .dataset import (
    STATIC,
    TRAIN,
    VALIDATION,
    WARMUP,
    WINDOW,
    Basins,
    Period,
    load,
    static_attributes,
)
from .metrics import median_difference, quartiles, score_basins

ROOT = Path(__file__).resolve().parents[2]
RAW = ROOT / "data" / "raw"
PACKED = ROOT / "data" / "basins.npz"
RUNS = ROOT / "runs"
RESULTS = ROOT / "results"

FOLDS = 5
KNOWN_SEEDS = range(5)
UNSEEN_SEEDS = range(3)
BUCKET_SEEDS = range(5)
# On validation years, averaging five donors raised the bucket model's median NSE at unseen gauges from 0.33 to 0.47.
DONORS = 5

GRID = [network.Config(hidden=h, dropout=d) for h in (64, 128) for d in (0.2, 0.4)]
TUNING_SEED = 100


def held_out(basins: int, fold: int) -> np.ndarray:
    """Every fifth gauge. Gauge numbers follow the map, so each fold draws on every region."""
    return np.arange(basins) % FOLDS == fold


def run_name(seed: int, fold: int | None = None) -> str:
    return f"known-seed{seed}" if fold is None else f"fold{fold}-seed{seed}"


def chosen_config() -> network.Config:
    path = RESULTS / "tuning.json"
    return network.Config(**json.loads(path.read_text())["chosen"]) if path.exists() else network.Config()


def _fit_network(name: str, config: network.Config, seed: int, fold: int | None) -> list[float]:
    torch.set_num_threads(1)
    path = RUNS / f"{name}.pt"
    if path.exists() and (done := network.restore(path)).config == config:
        return done.history
    basins = load(PACKED).until(VALIDATION)
    if fold is not None:
        basins = basins.pick(~held_out(len(basins), fold))
    trained = network.fit(basins, config, seed, log=lambda line: print(f"{name}: {line}", flush=True))
    part = path.with_suffix(".part")
    network.save(trained, part)
    part.rename(path)
    return trained.history


def _fit_bucket(seed: int) -> None:
    path = RUNS / f"bucket-seed{seed}.npz"
    if path.exists():
        return
    parameters, skill = bucket.calibrate(load(PACKED).until(VALIDATION), seed)
    np.savez(path, parameters=parameters, skill=skill)
    print(f"bucket seed {seed}: median training NSE {np.median(skill):.3f}", flush=True)


def _pool(jobs: int) -> ProcessPoolExecutor:
    # One thread per process: results then do not depend on how work is split between threads.
    os.environ |= {"OMP_NUM_THREADS": "1", "OPENBLAS_NUM_THREADS": "1"}
    RUNS.mkdir(exist_ok=True)
    return ProcessPoolExecutor(jobs, mp_context=get_context("spawn"))


def tune(jobs: int) -> None:
    """Choose network size and dropout by validation loss, with a seed the final runs do not use."""
    with _pool(jobs) as pool:
        futures = [pool.submit(_fit_network, f"tune-h{c.hidden}-d{c.dropout}", c, TUNING_SEED, None) for c in GRID]
        losses = [min(f.result()) for f in futures]
    table = [{"hidden": c.hidden, "dropout": c.dropout, "loss": round(v, 4)} for c, v in zip(GRID, losses, strict=True)]
    chosen = GRID[int(np.argmin(losses))]
    write_json(RESULTS / "tuning.json", {"validation_loss": table, "chosen": chosen.__dict__})
    print(json.dumps(table, indent=2))


def train(jobs: int) -> None:
    """Fit everything the evaluation needs. Data after the validation period is never loaded into a fit."""
    config = chosen_config()
    with _pool(jobs) as pool:
        futures = [pool.submit(_fit_bucket, seed) for seed in BUCKET_SEEDS]
        futures += [pool.submit(_fit_network, run_name(s), config, s, None) for s in KNOWN_SEEDS]
        futures += [pool.submit(_fit_network, run_name(s, k), config, s, k) for s in UNSEEN_SEEDS for k in range(FOLDS)]
        for future in futures:
            future.result()


Predictions = dict[str, list[np.ndarray]]


def predict_known(basins: Basins, period: Period) -> Predictions:
    """Flow (basin, day of period) from each method; several entries where a method has several seeds."""
    fitted = basins.until(VALIDATION)
    days = period.days
    return {
        "network": [network.predict(network.restore(RUNS / f"{run_name(s)}.pt"), basins, period) for s in KNOWN_SEEDS],
        "bucket": [bucket.predict(basins, bucket_parameters(s))[:, days] for s in BUCKET_SEEDS],
        "ridge": [baselines.ridge_per_basin(fitted, basins)[:, days]],
        "climatology": [baselines.climatology(fitted, basins.flow.shape[1])[:, days]],
    }


def predict_unseen(basins: Basins, period: Period) -> Predictions:
    """The same, but every method predicts a gauge from models fitted without that gauge's flow."""
    fitted = basins.until(VALIDATION)
    days = period.days
    seeds = {"network": UNSEEN_SEEDS, "bucket": BUCKET_SEEDS, "ridge": range(1), "climatology": range(1)}
    out = {name: [np.empty((len(basins), days.stop - days.start)) for _ in s] for name, s in seeds.items()}
    for fold in range(FOLDS):
        held = held_out(len(basins), fold)
        targets, donors = basins.pick(held), fitted.pick(~held)
        near = baselines.nearest(targets, donors, DONORS)
        for s in UNSEEN_SEEDS:
            trained = network.restore(RUNS / f"{run_name(s, fold)}.pt")
            out["network"][s][held] = network.predict(trained, targets, period)
        for s in BUCKET_SEEDS:
            out["bucket"][s][held] = bucket.predict_from_donors(targets, bucket_parameters(s)[~held][near])[:, days]
        out["ridge"][0][held] = baselines.ridge_regional(donors, targets)[:, days]
        out["climatology"][0][held] = baselines.climatology(donors, basins.flow.shape[1])[near[:, 0]][:, days]
    return out


def bucket_parameters(seed: int) -> np.ndarray:
    with np.load(RUNS / f"bucket-seed{seed}.npz") as f:
        return f["parameters"]


def summarise(predictions: Predictions, observed: np.ndarray) -> tuple[dict, dict]:
    """Quartiles over basins for each method (seeds averaged into one prediction), and the per-basin scores."""
    ensemble = {m: score_basins(np.mean(p, axis=0), observed) for m, p in predictions.items()}
    single = {m: [score_basins(run, observed) for run in p] for m, p in predictions.items()}
    summary = {}
    for method, scores in ensemble.items():
        summary[method] = {
            "runs": len(single[method]),
            **{name: quartiles(v) for name, v in scores.items()},
            "median_nse_of_each_run": [round(float(np.median(r["nse"])), 3) for r in single[method]],
            "median_kge_of_each_run": [round(float(np.median(r["kge"])), 3) for r in single[method]],
            "basins_with_negative_nse": int((scores["nse"] < 0).sum()),
        }
        if method != "network":
            network_scores = ensemble["network"]
            summary[method] |= {
                "basins_beating_network": {k: int((scores[k] > network_scores[k]).sum()) for k in ("nse", "kge")},
                "basins_beating_each_network_run_nse": [
                    int((scores["nse"] > run["nse"]).sum()) for run in single["network"]
                ],
                "network_nse_minus_this": median_difference(ensemble["network"]["nse"], scores["nse"]),
            }
    return summary, ensemble


def climate_groups(basins: Basins) -> np.ndarray:
    """Thresholds fixed before any test result was seen."""
    static = dict(zip(STATIC, static_attributes(basins).T, strict=True))
    return np.where(static["snow_fraction"] >= 0.3, "snowy", np.where(static["aridity"] >= 1, "dry", "wet"))


def evaluate(period: Period) -> dict:
    basins = load(PACKED)
    # Scoring on validation must not even hold later data; scoring on test needs everything.
    basins = basins.until(period)
    observed = basins.flow[:, period.days]
    groups = climate_groups(basins)
    static = dict(zip(STATIC, static_attributes(basins).T, strict=True))
    yielded = np.nanmean(basins.flow[:, TRAIN.days], axis=1) / static["mean_precipitation"]
    result = {
        "period": {"name": period.name, "start": period.start, "end": period.end},
        "trained_on": {"start": TRAIN.start, "end": TRAIN.end},
        "input_days": [WARMUP + 1, WINDOW],
        "basins": len(basins),
        "data_sha256": load(PACKED).digest(),
        "config": chosen_config().__dict__,
        "experiments": {},
    }
    rows = [
        {
            "site": str(basins.sites[i]),
            "name": str(basins.names[i]),
            "group": str(groups[i]),
            "aridity": round(float(static["aridity"][i]), 2),
            "snow_fraction": round(float(static["snow_fraction"][i]), 2),
            "flow_over_rain": round(float(yielded[i]), 2),
        }
        for i in range(len(basins))
    ]
    figures = {}
    for name, predict in (("known", predict_known), ("unseen", predict_unseen)):
        predictions = predict(basins, period)
        summary, scores = summarise(predictions, observed)
        by_group = {
            g: {
                "basins": int((groups == g).sum()),
                "median_nse": {m: round(float(np.median(s["nse"][groups == g])), 3) for m, s in scores.items()},
            }
            for g in ("wet", "dry", "snowy")
        }
        result["experiments"][name] = {"methods": summary, "by_climate": by_group}
        for i, row in enumerate(rows):
            row[name] = {m: [round(float(s[k][i]), 3) for k in ("nse", "kge", "peak_bias")] for m, s in scores.items()}
        figures[name] = {"scores": scores, "ensemble": {m: np.mean(p, axis=0) for m, p in predictions.items()}}
    result["per_basin_columns"] = ["nse", "kge", "peak_bias"]
    result["per_basin"] = rows
    return {"result": result, "figures": figures, "basins": basins, "observed": observed}


def write_json(path: Path, value: dict) -> None:
    path.write_text(json.dumps(value, indent=1) + "\n")
