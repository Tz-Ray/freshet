"""Download, cache and parse the raw records: USGS daily flow, USGS site descriptions, Daymet daily weather."""

import csv
import gzip
import time
import urllib.error
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from importlib import resources
from pathlib import Path

import numpy as np

USGS = "https://waterservices.usgs.gov/nwis"
DAYMET = "https://daymet.ornl.gov/single-pixel/api/data"
USER_AGENT = "freshet-forecast/0.1"
FIRST_DAY = np.datetime64("1980-01-01")
LAST_DAY = np.datetime64("2020-09-30")
DAYS = np.arange(FIRST_DAY, LAST_DAY + np.timedelta64(1, "D"))

WEATHER = ("prcp", "tmax", "tmin", "srad", "vp", "dayl")
KM2_PER_SQUARE_MILE = 2.589988
M3_PER_CUBIC_FOOT = 0.028316846592


@dataclass(frozen=True)
class Gauge:
    site: str
    river: str
    region: str


@dataclass(frozen=True)
class Site:
    site: str
    name: str
    kind: str
    latitude: float
    longitude: float
    area_km2: float


def candidates() -> list[Gauge]:
    with resources.files(__package__).joinpath("gauges.csv").open() as f:
        return [Gauge(**row) for row in csv.DictReader(f)]


def get(url: str, attempts: int = 6) -> str | None:
    """Body of `url`, or None if the service says it has no such data. Waits longer after each failure."""
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT, "Accept-Encoding": "gzip"})
    for attempt in range(attempts):
        try:
            with urllib.request.urlopen(request, timeout=120) as response:
                body = response.read()
                if response.headers.get("Content-Encoding") == "gzip":
                    body = gzip.decompress(body)
                return body.decode()
        except urllib.error.HTTPError as e:
            if e.code in (400, 404):
                return None
            error = e
        except (urllib.error.URLError, TimeoutError, ConnectionError) as e:
            error = e
        if attempt + 1 < attempts:
            time.sleep(2.0 * 2**attempt)
    raise RuntimeError(f"gave up on {url}") from error


def cached(path: Path, url: str) -> str | None:
    """`url` through a gzip file at `path`. An empty file records that the service had nothing."""
    if not path.exists():
        body = get(url) or ""
        part = path.with_suffix(".part")
        part.write_bytes(gzip.compress(body.encode(), mtime=0))
        part.rename(path)
    return gzip.decompress(path.read_bytes()).decode() or None


def _rdb_rows(text: str) -> list[dict[str, str]]:
    lines = [line for line in text.splitlines() if line and not line.startswith("#")]
    if not lines:
        return []
    header = lines[0].split("\t")
    # The line after the header gives column widths, not data.
    return [dict(zip(header, line.split("\t"), strict=False)) for line in lines[2:]]


def parse_site(text: str) -> Site:
    row = _rdb_rows(text)[0]
    area = row["contrib_drain_area_va"] or row["drain_area_va"]
    return Site(
        site=row["site_no"],
        name=row["station_nm"],
        kind=row["site_tp_cd"],
        latitude=float(row["dec_lat_va"]),
        longitude=float(row["dec_long_va"]),
        area_km2=float(area) * KM2_PER_SQUARE_MILE if area else float("nan"),
    )


def parse_flow(text: str, days: np.ndarray = DAYS) -> np.ndarray:
    """Daily mean flow in cubic feet per second on each of `days`; NaN where missing, iced or flagged."""
    rows = _rdb_rows(text)
    flow = np.full(len(days), np.nan)
    columns = [c for c in (rows[0] if rows else ()) if c.endswith("_00060_00003")]
    if not columns:
        return flow
    # A few gauges list a retired sensor next to the current one: keep the fuller record.
    column = max(columns, key=lambda c: sum(bool(r.get(c)) for r in rows))
    for row in rows:
        i = (np.datetime64(row["datetime"]) - days[0]).astype(int)
        try:
            value = float(row.get(column, ""))
        except ValueError:
            continue
        if 0 <= i < len(days) and value >= 0:
            flow[i] = value
    return flow


def parse_weather(text: str, days: np.ndarray = DAYS) -> tuple[np.ndarray, float]:
    """Weather, shaped (day, variable), and the pixel's elevation in metres.

    Daymet years always have 365 days, so 31 December is absent in leap years. It is filled by interpolation.
    """
    lines = text.splitlines()
    elevation = next(float(line.split()[1]) for line in lines if line.startswith("Elevation:"))
    start = next(i for i, line in enumerate(lines) if line.startswith("year,yday"))
    header = [name.split(" ")[0] for name in lines[start].split(",")]
    table = np.array([line.split(",") for line in lines[start + 1 :] if line], dtype=float)
    dates = np.array([f"{int(y)}-01-01" for y in table[:, 0]], dtype="datetime64[D]") + (table[:, 1].astype(int) - 1)
    at = (dates - days[0]).astype(int)
    inside = (at >= 0) & (at < len(days))
    weather = np.full((len(days), len(WEATHER)), np.nan)
    weather[at[inside]] = table[inside][:, [header.index(v) for v in WEATHER]]
    missing = np.isnan(weather[:, 0])
    known = np.flatnonzero(~missing)
    for column in weather.T:
        column[missing] = np.interp(np.flatnonzero(missing), known, column[known])
    return weather, elevation


def cfs_to_mm_per_day(flow: np.ndarray, area_km2: float) -> np.ndarray:
    return flow * M3_PER_CUBIC_FOOT * 86400 / (area_km2 * 1e6) * 1000


def site_text(raw: Path, site: str) -> str | None:
    return cached(raw / f"{site}.site.rdb.gz", f"{USGS}/site/?format=rdb&sites={site}&siteOutput=expanded")


def flow_text(raw: Path, site: str) -> str | None:
    query = f"format=rdb&sites={site}&parameterCd=00060&statCd=00003&startDT={FIRST_DAY}&endDT={LAST_DAY}"
    return cached(raw / f"{site}.flow.rdb.gz", f"{USGS}/dv/?{query}")


def weather_text(raw: Path, site: Site) -> str | None:
    query = (
        f"lat={site.latitude:.5f}&lon={site.longitude:.5f}&vars={','.join(WEATHER)}&start={FIRST_DAY}&end={LAST_DAY}"
    )
    return cached(raw / f"{site.site}.weather.csv.gz", f"{DAYMET}?{query}")


def fetch_all(raw: Path, workers: int = 3) -> None:
    raw.mkdir(parents=True, exist_ok=True)

    def one(gauge: Gauge) -> str:
        text = site_text(raw, gauge.site)
        if text is None:
            return f"{gauge.site}  unknown to USGS"
        site = parse_site(text)
        flow_text(raw, gauge.site)
        weather_text(raw, site)
        return f"{gauge.site}  {site.name}"

    with ThreadPoolExecutor(workers) as pool:
        for line in pool.map(one, candidates()):
            print(line, flush=True)
