"""One LSTM for all basins: 270 to 365 days of weather in, flow on the last day out."""

import copy
from dataclasses import dataclass
from pathlib import Path

import numpy as np
import torch
from torch import nn

from .dataset import (
    BLOCK,
    TRAIN,
    VALIDATION,
    WARMUP,
    WINDOW,
    Basins,
    Period,
    Scaling,
    covering_starts,
    training_flow_std,
    training_starts,
)


@dataclass(frozen=True)
class Config:
    hidden: int = 128
    dropout: float = 0.4
    learning_rate: float = 1e-3
    batch: int = 32
    epochs: int = 30


class RainfallRunoff(nn.Module):
    def __init__(self, inputs: int, hidden: int, dropout: float):
        super().__init__()
        self.lstm = nn.LSTM(inputs, hidden, batch_first=True)
        self.dropout = nn.Dropout(dropout)
        self.head = nn.Linear(hidden, 1)
        # Start with the forget gate open, so that the network can learn year-long memory (Kratzert et al., 2019).
        with torch.no_grad():
            self.lstm.bias_ih_l0[hidden : 2 * hidden] = 3.0

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        """(window, day, input) to scaled flow on the days after the warm-up."""
        states, _ = self.lstm(x)
        return self.head(self.dropout(states[:, WARMUP:])).squeeze(-1)


@dataclass
class Trained:
    config: Config
    model: RainfallRunoff
    scaling: Scaling
    history: list[float]


def device() -> torch.device:
    return torch.device("cuda" if torch.cuda.is_available() else "cpu")


def windows(weather: np.ndarray, static: np.ndarray, basin: np.ndarray, start: np.ndarray) -> torch.Tensor:
    x = weather[basin[:, None], start[:, None] + np.arange(WINDOW)]
    s = np.broadcast_to(static[basin][:, None], (len(basin), WINDOW, static.shape[1]))
    return torch.from_numpy(np.concatenate([x, s], axis=2))


def epoch_windows(basins: int, rng: np.random.Generator) -> tuple[np.ndarray, np.ndarray]:
    """Every basin's training windows for one epoch, each basin shifted by its own random phase, in random order."""
    starts = [training_starts(TRAIN, int(rng.integers(BLOCK))) for _ in range(basins)]
    pairs = np.concatenate([np.stack([np.full(len(s), b), s], 1) for b, s in enumerate(starts)])
    pairs = pairs[rng.permutation(len(pairs))]
    return pairs[:, 0], pairs[:, 1]


def nse_loss(predicted: torch.Tensor, observed: torch.Tensor, spread: torch.Tensor) -> torch.Tensor:
    """Squared error divided by each basin's own variability, so that small and dry rivers count as much as wet ones."""
    known = torch.isfinite(observed)
    error = torch.where(known, predicted - torch.nan_to_num(observed), 0.0) / (spread[:, None] + 0.1)
    return (error**2).sum() / known.sum()


def predict(trained: Trained, basins: Basins, period: Period) -> np.ndarray:
    """Flow in mm/day (basin, day of period). Observed flow is not an input."""
    weather, static = trained.scaling.inputs(basins)
    starts = covering_starts(period)
    basin, start = (a.ravel() for a in np.meshgrid(np.arange(len(basins)), starts, indexing="ij"))
    out = np.full((len(basins), period.days.stop), np.nan, dtype=np.float32)
    trained.model.eval()
    with torch.inference_mode():
        for chunk in np.array_split(np.arange(len(basin)), max(1, len(basin) // 256)):
            x = windows(weather, static, basin[chunk], start[chunk]).to(device())
            flow = trained.model(x).cpu().numpy() * trained.scaling.flow_std + trained.scaling.flow_mean
            out[basin[chunk][:, None], start[chunk][:, None] + np.arange(WARMUP, WINDOW)] = flow
    return np.maximum(out[:, period.days], 0)


def validation_loss(trained: Trained, basins: Basins, spread: np.ndarray) -> float:
    error = (predict(trained, basins, VALIDATION) - basins.flow[:, VALIDATION.days]) / (spread[:, None] + 0.1)
    return float(np.nanmean(error**2))


def fit(basins: Basins, config: Config, seed: int, log=print) -> Trained:
    """Train on the training period of `basins`; keep the epoch with the least validation-period loss."""
    torch.manual_seed(seed)
    rng = np.random.default_rng(seed)
    scaling = Scaling.learn(basins)
    weather, static = scaling.inputs(basins)
    flow = basins.flow.astype(np.float32)
    spread = training_flow_std(basins).astype(np.float32)
    model = RainfallRunoff(weather.shape[2] + static.shape[1], config.hidden, config.dropout).to(device())
    trained = Trained(config, model, scaling, [])
    optimiser = torch.optim.Adam(model.parameters(), lr=config.learning_rate)
    schedule = torch.optim.lr_scheduler.CosineAnnealingLR(optimiser, config.epochs, config.learning_rate / 20)
    best = None
    for epoch in range(config.epochs):
        model.train()
        basin, start = epoch_windows(len(basins), rng)
        for i in range(0, len(basin), config.batch):
            b, s = basin[i : i + config.batch], start[i : i + config.batch]
            x = windows(weather, static, b, s).to(device())
            y = torch.from_numpy(flow[b[:, None], s[:, None] + np.arange(WARMUP, WINDOW)]).to(device())
            loss = nse_loss(
                model(x) * scaling.flow_std + scaling.flow_mean, y, torch.from_numpy(spread[b]).to(device())
            )
            optimiser.zero_grad()
            loss.backward()
            nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            optimiser.step()
        schedule.step()
        trained.history.append(validation_loss(trained, basins, spread))
        if trained.history[-1] == min(trained.history):
            best = copy.deepcopy(model.state_dict())
        log(f"epoch {epoch + 1}/{config.epochs}  validation loss {trained.history[-1]:.4f}")
    model.load_state_dict(best)
    return trained


def save(trained: Trained, path: Path) -> None:
    torch.save(
        {
            "state": trained.model.state_dict(),
            "config": trained.config.__dict__,
            "scaling": {k: np.asarray(v).tolist() for k, v in trained.scaling.__dict__.items()},
            "history": trained.history,
        },
        path,
    )


def restore(path: Path) -> Trained:
    saved = torch.load(path, map_location=device(), weights_only=True)
    scaling = Scaling(**{k: np.asarray(v) if isinstance(v, list) else v for k, v in saved["scaling"].items()})
    config = Config(**saved["config"])
    model = RainfallRunoff(len(scaling.weather_mean) + len(scaling.static_mean), config.hidden, config.dropout)
    model.load_state_dict(saved["state"])
    return Trained(config, model.to(device()), scaling, saved["history"])
