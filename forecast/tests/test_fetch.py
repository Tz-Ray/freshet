from pathlib import Path

import numpy as np
import pytest

from freshet_forecast.fetch import candidates, cfs_to_mm_per_day, parse_flow, parse_site, parse_weather

FIXTURES = Path(__file__).parent / "fixtures"
DAYS = np.arange(np.datetime64("2008-12-28"), np.datetime64("2009-01-04"))


def read(name: str) -> str:
    return (FIXTURES / name).read_text()


def test_candidate_list_has_no_repeats():
    sites = [g.site for g in candidates()]
    assert len(set(sites)) == len(sites)
    assert all(len(s) == 8 and s.isdigit() for s in sites)


def test_site():
    site = parse_site(read("site.rdb"))
    assert (site.site, site.kind) == ("01022500", "ST")
    assert "Narraguagus" in site.name
    assert site.area_km2 == pytest.approx(227 * 2.589988, rel=1e-3)
    assert (site.latitude, site.longitude) == pytest.approx((44.608, -67.935), abs=0.01)


def test_flow_lands_on_its_own_day():
    flow = parse_flow(read("flow.rdb"), DAYS)
    rows = [line.split("\t") for line in read("flow.rdb").splitlines() if line.startswith("USGS")]
    assert np.isnan(flow[0])  # 28 December was not requested
    assert flow[1:].tolist() == [float(r[3]) for r in rows]


def test_unusable_flow_values_become_missing():
    lines = read("flow.rdb").splitlines()
    first = next(i for i, line in enumerate(lines) if line.startswith("USGS"))
    for i, bad in enumerate(("Ice", "", "-999999")):
        fields = lines[first + i].split("\t")
        lines[first + i] = "\t".join([*fields[:3], bad, *fields[4:]])
    assert np.isnan(parse_flow("\n".join(lines), DAYS)).tolist() == [True] * 4 + [False] * 3


def test_no_flow_series_gives_an_empty_record():
    assert np.isnan(parse_flow("# No sites found\n", DAYS)).all()


def test_weather_fills_the_day_daymet_leaves_out_of_leap_years():
    days = DAYS[1:]
    weather, elevation = parse_weather(read("weather.csv"), days)
    table = [line.split(",") for line in read("weather.csv").splitlines() if line.startswith("200")]
    assert [row[:2] for row in table[:3]] == [["2008", "364"], ["2008", "365"], ["2009", "1"]]
    dayl, prcp, srad, tmax, tmin, vp = map(float, table[1][2:])
    assert days[1] == np.datetime64("2008-12-30")  # day 365 of a leap year
    assert weather[1].tolist() == [prcp, tmax, tmin, srad, vp, dayl]
    np.testing.assert_allclose(weather[2], (weather[1] + weather[3]) / 2)
    assert elevation == float(read("weather.csv").split("Elevation:")[1].split()[0])


def test_unit_conversion():
    # One cubic foot per second for a day, spread over a square mile (5280 ft a side), at 304.8 mm to the foot.
    assert cfs_to_mm_per_day(np.array([1.0]), 2.589988)[0] == pytest.approx(86400 / 5280**2 * 304.8, rel=1e-5)
