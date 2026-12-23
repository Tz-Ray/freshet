"""The basin records as arrays, the time splits, and the scaling learned from the training period."""

import csv
import hashlib
from dataclasses import dataclass, replace
from pathlib import Path

import numpy as np

from .fetch import (
    DAYS,
    WEATHER,
    Gauge,
    candidates,
    cfs_to_mm_per_day,
    flow_text,
    parse_flow,
    parse_site,
    parse_weather,
    site_text,
    weather_text,
)


@dataclass(frozen=True)
class Period:
    name: str
    start: str
    end: str

    @property
    def days(self) -> slice:
        first = (np.datetime64(self.start) - DAYS[0]).astype(int)
        last = (np.datetime64(self.end) - DAYS[0]).astype(int)
        return slice(int(first), int(last) + 1)


TRAIN = Period("train", "1980-10-01", "2000-09-30")
VALIDATION = Period("validation", "2000-10-01", "2005-09-30")
TEST = Period("test", "2005-10-01", "2020-09-30")
PERIODS = {p.name: p for p in (TRAIN, VALIDATION, TEST)}

WARMUP = 270
BLOCK = 95
WINDOW = WARMUP + BLOCK

AREA_KM2 = (10, 2500)
COMPLETE = 0.95

STATIC = (
    "log10_area",
    "latitude",
    "elevation",
    "mean_precipitation",
    "mean_evaporative_demand",
    "aridity",
    "snow_fraction",
    "heavy_rain_frequency",
    "dry_day_frequency",
)


@dataclass(frozen=True)
class Basins:
    """Arrays indexed (basin, day[, variable]). Flow is in mm/day over the basin, NaN where missing."""

    sites: np.ndarray
    names: np.ndarray
    regions: np.ndarray
    latitude: np.ndarray
    longitude: np.ndarray
    area_km2: np.ndarray
    elevation: np.ndarray
    weather: np.ndarray
    flow: np.ndarray

    def __len__(self) -> int:
        return len(self.sites)

    def until(self, period: Period) -> "Basins":
        """A copy that holds nothing after `period`, so later values cannot influence anything by accident."""
        end = period.days.stop
        return replace(self, weather=self.weather[:, :end].copy(), flow=self.flow[:, :end].copy())

    def pick(self, index: np.ndarray) -> "Basins":
        return Basins(**{k: v[index] for k, v in self.__dict__.items()})

    def digest(self) -> str:
        h = hashlib.sha256()
        for array in (self.sites.astype("S8"), self.weather.astype("<f4"), self.flow.astype("<f4")):
            h.update(np.ascontiguousarray(array).tobytes())
        return h.hexdigest()


def evaporative_demand(weather: np.ndarray, latitude: np.ndarray) -> np.ndarray:
    """Potential evapotranspiration in mm/day, from temperature and day length geometry (Oudin et al., 2005)."""
    day = day_of_year(weather.shape[1])[None, :]
    phi = np.radians(latitude)[:, None]
    angle = 2 * np.pi * day / 365
    declination = 0.409 * np.sin(angle - 1.39)
    sunset = np.arccos(np.clip(-np.tan(phi) * np.tan(declination), -1, 1))
    radiation = (
        (24 * 60 / np.pi * 0.0820 * (1 + 0.033 * np.cos(angle)))
        * (sunset * np.sin(phi) * np.sin(declination) + np.cos(phi) * np.cos(declination) * np.sin(sunset))
    )  # fmt: skip
    return radiation / 2.45 * np.maximum(mean_temperature(weather) + 5, 0) / 100


def mean_temperature(weather: np.ndarray) -> np.ndarray:
    return (weather[..., WEATHER.index("tmax")] + weather[..., WEATHER.index("tmin")]) / 2


def day_of_year(n: int) -> np.ndarray:
    days = DAYS[:n]
    return (days - days.astype("datetime64[Y]").astype("datetime64[D]")).astype(int) + 1


def static_attributes(basins: Basins) -> np.ndarray:
    """One row of `STATIC` per basin. Climate indices use training-period weather only; flow is never used."""
    days = TRAIN.days
    rain = basins.weather[:, days, WEATHER.index("prcp")]
    demand = evaporative_demand(basins.weather, basins.latitude)[:, days]
    cold = mean_temperature(basins.weather)[:, days] < 0
    mean_rain = rain.mean(1)
    return np.stack(
        [
            np.log10(basins.area_km2),
            basins.latitude,
            basins.elevation,
            mean_rain,
            demand.mean(1),
            demand.mean(1) / mean_rain,
            (rain * cold).sum(1) / rain.sum(1),
            (rain >= 5 * mean_rain[:, None]).mean(1),
            (rain < 1).mean(1),
        ],
        axis=1,
    )


@dataclass(frozen=True)
class Scaling:
    """Everything the network needs to know about units. Learned from the training days of the training basins."""

    weather_mean: np.ndarray
    weather_std: np.ndarray
    static_mean: np.ndarray
    static_std: np.ndarray
    flow_mean: float
    flow_std: float

    @staticmethod
    def learn(basins: Basins) -> "Scaling":
        weather = basins.weather[:, TRAIN.days].reshape(-1, len(WEATHER))
        static = static_attributes(basins)
        flow = basins.flow[:, TRAIN.days]
        return Scaling(
            weather.mean(0),
            weather.std(0),
            static.mean(0),
            static.std(0) + 1e-6,
            float(np.nanmean(flow)),
            float(np.nanstd(flow)),
        )

    def inputs(self, basins: Basins) -> tuple[np.ndarray, np.ndarray]:
        weather = (basins.weather - self.weather_mean) / self.weather_std
        static = (static_attributes(basins) - self.static_mean) / self.static_std
        return weather.astype(np.float32), static.astype(np.float32)


def training_flow_std(basins: Basins) -> np.ndarray:
    return np.nanstd(basins.flow[:, TRAIN.days], axis=1)


def training_starts(period: Period, phase: int) -> np.ndarray:
    """First input day of each window whose target block lies wholly inside `period`, shifted by `phase` days."""
    days = period.days
    return np.arange(days.start - WARMUP + phase, days.stop - WINDOW + 1, BLOCK)


def covering_starts(period: Period) -> np.ndarray:
    """First input day of windows whose target blocks cover every day of `period`; the last two may overlap."""
    days = period.days
    starts = np.arange(days.start - WARMUP, days.stop - WINDOW + 1, BLOCK)
    last = days.stop - WINDOW
    return starts if starts[-1] == last else np.append(starts, last)


def screen(gauge: Gauge, raw: Path) -> tuple[dict, dict | None]:
    """A report line for the gauge, and its data if it passes every check."""
    report = {"site": gauge.site, "name": "", "region": gauge.region, "area_km2": "", "status": "kept"}
    text = site_text(raw, gauge.site)
    if text is None:
        return report | {"status": "dropped: unknown to USGS"}, None
    site = parse_site(text)
    report |= {"name": site.name, "area_km2": round(site.area_km2, 1)}
    if site.kind != "ST" or gauge.river.lower() not in site.name.lower():
        return report | {"status": f"dropped: not the expected river ({gauge.river})"}, None
    if not AREA_KM2[0] <= site.area_km2 <= AREA_KM2[1]:
        return report | {"status": f"dropped: area outside {AREA_KM2[0]}-{AREA_KM2[1]} km2 or unknown"}, None
    flow = parse_flow(flow_text(raw, gauge.site) or "")
    for period in PERIODS.values():
        share = np.isfinite(flow[period.days]).mean()
        if share < COMPLETE:
            return report | {"status": f"dropped: {share:.0%} of {period.name} days have flow"}, None
    weather, elevation = parse_weather(weather_text(raw, site) or "")
    data = {
        "sites": site.site,
        "names": site.name,
        "regions": gauge.region,
        "latitude": site.latitude,
        "longitude": site.longitude,
        "area_km2": site.area_km2,
        "elevation": elevation,
        "weather": weather,
        "flow": cfs_to_mm_per_day(flow, site.area_km2),
    }
    return report, data


def build(raw: Path, packed: Path, report_path: Path) -> Basins:
    """Screen every candidate gauge, write the kept ones to `packed` and the outcome of each to `report_path`."""
    reports, kept = zip(*(screen(g, raw) for g in candidates()), strict=True)
    with report_path.open("w", newline="") as f:
        writer = csv.DictWriter(f, reports[0].keys(), lineterminator="\n")
        writer.writeheader()
        writer.writerows(reports)
    rows = [k for k in kept if k]
    basins = Basins(**{key: np.array([row[key] for row in rows]) for key in rows[0]})
    np.savez_compressed(packed, **basins.__dict__)
    return basins


def load(packed: Path) -> Basins:
    if not packed.exists():
        raise SystemExit("no data yet: run `freshet-forecast fetch` first")
    with np.load(packed) as f:
        return Basins(**{key: f[key] for key in f.files})
