"""The reference calculation against published worked examples, closed forms and conservation of volume."""

import re
from itertools import pairwise
from math import exp
from pathlib import Path

import pytest

from freshet_pond.design import Cover, Design
from freshet_pond.reference import (
    ACRE,
    calculate,
    composite_cn,
    graphical_peak,
    hydrograph,
    orifice,
    pond_outflow,
    pond_volume,
    route,
    runoff_in,
    storage_ratio,
    unit_hydrograph,
)
from freshet_pond.tables import TYPE_II

CURVE_NUMBERS = (40, 45, 50, 55, 60, 65, 70, 75, 80, 85, 90, 95, 98)


@pytest.mark.parametrize(
    ("rain", "printed"),
    [
        (2, (0, 0, 0, 0.02, 0.06, 0.14, 0.24, 0.38, 0.56, 0.80, 1.09, 1.48, 1.77)),
        (3, (0, 0.02, 0.09, 0.19, 0.33, 0.51, 0.71, 0.96, 1.25, 1.59, 1.98, 2.45, 2.77)),
        (5, (0.24, 0.44, 0.69, 0.98, 1.30, 1.65, 2.04, 2.45, 2.89, 3.37, 3.88, 4.42, 4.76)),
        (8, (1.25, 1.74, 2.25, 2.78, 3.33, 3.89, 4.46, 5.04, 5.63, 6.21, 6.81, 7.40, 7.76)),
        (12, (3.38, 4.19, 5.00, 5.79, 6.56, 7.32, 8.05, 8.76, 9.45, 10.11, 10.76, 11.39, 11.76)),
    ],
)
def test_runoff_matches_tr55_table_2_1(rain, printed):
    assert [runoff_in(rain, cn) for cn in CURVE_NUMBERS] == pytest.approx(printed, abs=0.0051)


def test_tr55_example_2_1():
    """250 acres of pasture, 30 percent on group B and 70 percent on group C soil, 6.0 inches of rain."""
    cn = composite_cn((Cover("Pasture, good", "B", 75), Cover("Pasture, good", "C", 175)))
    assert cn == pytest.approx(70.1)
    assert round(runoff_in(6.0, round(cn)), 2) == 2.81


def test_tr55_example_4_1():
    """0.39 square miles, CN 75, Tc 1.53 h, 6.0 inches: 345 cfs. TR-55 reads the unit peak off a chart, hence 1 percent."""
    assert runoff_in(6.0, 75) == pytest.approx(3.28, abs=0.005)
    assert graphical_peak(6.0, 75, 1.53, 0.39 * 640) == pytest.approx(345, rel=0.01)


def test_tr55_example_6_1():
    """75 acres, 3.4 inches of runoff, 360 cfs in and 180 cfs out: Vs/Vr = 0.28 and 5.9 acre-feet."""
    assert storage_ratio(180 / 360) == pytest.approx(0.28, abs=0.005)
    assert storage_ratio(180 / 360) * 3.4 / 12 * 75 == pytest.approx(5.9, abs=0.05)


def test_routing_matches_applied_hydrology():
    """Chow, Maidment and Mays, section 8.2: a one-acre pond with vertical sides that drains through a 5 ft pipe.

    Data and answers as shown, in whole cfs, in University of Texas lecture slides that work the book's example.
    """
    depths = [0.5 * i for i in range(21)]
    outflows = [0, 3, 8, 17, 30, 43, 60, 78, 97, 117, 137, 156, 173, 190, 205, 218, 231, 242, 253, 264, 275]
    inflow = [0, 60, 120, 180, 240, 300, 360, 320, 280, 240, 200, 160, 120, 80]
    printed = [0, 2, 17, 61, 123, 182, 230, 259, 270, 267, 255, 235, 207, 169]
    routed = route(inflow, 600, depths, [ACRE * h for h in depths], outflows)
    assert routed.outflow == pytest.approx(printed, abs=0.55)


def test_linear_reservoir_has_a_closed_form():
    """With O = S/k and constant inflow I, O = I (1 - exp(-t/k))."""
    k, step, steps = 3600.0, 10.0, 1000
    depths = [0.0, 10.0]
    volumes = [0.0, 1e6]
    routed = route([5.0] * (steps + 1), step, depths, volumes, [v / k for v in volumes])
    assert routed.outflow == pytest.approx([5 * (1 - exp(-i * step / k)) for i in range(steps + 1)], abs=1e-5)


def test_unit_hydrograph_has_unit_volume_and_the_scs_peak():
    lag, step = 0.6, 0.025
    weights = unit_hydrograph(lag, step)
    peak_time = step / 2 + lag
    assert sum(weights) == pytest.approx(1, abs=1e-12)
    peak_cfs_per_square_mile = max(weights) / step * 640 * ACRE / 12 / 3600
    assert peak_cfs_per_square_mile * peak_time == pytest.approx(484, rel=0.01)  # a step mean clips the tip


def test_pond_volume_is_the_integral_of_its_surface():
    d = Design()
    n, h = 2000, 5.0

    def surface(y):
        return (d.bottom_length + 2 * d.side_slope * y) * (d.bottom_width + 2 * d.side_slope * y)

    midpoints = sum(surface((i + 0.5) * h / n) for i in range(n)) * h / n
    assert pond_volume(d, h) == pytest.approx(midpoints, rel=1e-6)


@pytest.mark.parametrize("storm", range(3))
def test_volume_is_conserved(storm):
    d = Design()
    s = calculate(d).storms[storm]
    step_s = d.step_h * 3600
    assert sum(s.post) * step_s == pytest.approx(s.post_runoff_in / 12 * d.site_acres * ACRE, rel=1e-12)
    out = (sum(s.routed.outflow) - s.routed.outflow[-1] / 2) * step_s
    assert out + s.routed.storage[-1] == pytest.approx(sum(s.post) * step_s, rel=1e-12)


@pytest.mark.parametrize("storm", range(3))
def test_routing_agrees_with_direct_integration(storm):
    """dh/dt = (I - O) / A by the midpoint method at a twentieth of the step, with no table and no storage indication."""
    d = Design()
    s = calculate(d).storms[storm]
    parts = 20
    dt = d.step_h * 3600 / parts
    h = peak_h = peak_o = 0.0

    def rate(inflow, y):
        surface = (d.bottom_length + 2 * d.side_slope * y) * (d.bottom_width + 2 * d.side_slope * y)
        return (inflow - pond_outflow(d, y)) / surface

    for i1, i2 in pairwise(s.post):
        for k in range(parts):
            start, middle = (i1 + (i2 - i1) * (k + f) / parts for f in (0, 0.5))
            h = max(h + dt * rate(middle, max(h + dt / 2 * rate(start, h), 0)), 0)
            peak_h, peak_o = max(peak_h, h), max(peak_o, pond_outflow(d, h))
    assert max(s.routed.depth) == pytest.approx(peak_h, abs=0.01)
    assert max(s.routed.outflow) == pytest.approx(peak_o, rel=0.01)


@pytest.mark.parametrize("tc", (0.1, 0.2, 0.3, 0.5, 1.0, 1.5, 2.4))
def test_hydrograph_peak_is_near_the_graphical_method(tc):
    d = Design()
    peak = max(hydrograph(5.0, 80, tc, 20, d.step_h, 0.2))
    assert peak == pytest.approx(graphical_peak(5.0, 80, tc, 20), rel=0.09)


def test_outflow_never_falls_as_the_pond_rises():
    flows = [pond_outflow(Design(), i / 1000 * 6) for i in range(1001)]
    assert flows[0] == 0
    assert all(b >= a for a, b in pairwise(flows))


def test_orifice_does_not_jump_when_it_submerges():
    just_below, just_above = (orifice(1.25 + e, 3.75, 1.25, 0.6) for e in (-1e-9, 1e-9))
    assert just_below == pytest.approx(just_above, rel=1e-8)


def test_type_ii_table_is_the_one_in_the_java_module():
    java = Path(__file__).parents[2] / "hydro/src/main/java/dev/freshet/hydro/Storm.java"
    if not java.exists():
        pytest.skip("the hydro module is not checked out")
    table = re.search(r"TYPE_II = \{(.*?)\};", java.read_text(encoding="utf-8"), re.S).group(1)
    pairs = re.findall(r"\{([\d.]+), ([\d.]+)\}", table)
    assert [(float(h), float(f)) for h, f in pairs] == [(float(h), float(f)) for h, f in TYPE_II]
