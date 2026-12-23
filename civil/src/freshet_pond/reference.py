"""The design calculation in plain Python, written separately from the workbook so that the two can be compared.

Where a choice exists it is made differently from the workbook: runoff is spread forward step by step instead of being
convolved over a reversed window, and routing searches its table by bisection.
"""

from bisect import bisect_right
from collections.abc import Callable, Sequence
from dataclasses import dataclass
from itertools import pairwise
from math import ceil, log10, pi, sqrt

from freshet_pond.design import STAGES, STEPS, UH_ROWS, Cover, Design
from freshet_pond.tables import CURVE_NUMBERS, SOIL_GROUPS, STORAGE_TYPE_II, TYPE_II, UNIT_PEAK_TYPE_II

GRAVITY = 32.2  # ft/s2
ACRE = 43560.0  # ft2
CFS_PER_ACRE_INCH_PER_HOUR = ACRE / 12 / 3600


def interpolate(x: float, xs: Sequence[float], ys: Sequence[float]) -> float:
    """Linear interpolation. Beyond either end the nearest segment is extended."""
    i = min(max(bisect_right(xs, x) - 1, 0), len(xs) - 2)
    return ys[i] + (ys[i + 1] - ys[i]) * (x - xs[i]) / (xs[i + 1] - xs[i])


def composite_cn(cover: Sequence[Cover]) -> float:
    def cn(c: Cover) -> float:
        return c.cn_override or CURVE_NUMBERS[c.description][SOIL_GROUPS.index(c.soil_group)]

    return sum(cn(c) * c.acres for c in cover) / sum(c.acres for c in cover)


def retention_in(cn: float) -> float:
    return 1000 / cn - 10


def runoff_in(rain: float, cn: float, ia_ratio: float = 0.2) -> float:
    s = retention_in(cn)
    effective = rain - ia_ratio * s
    return effective**2 / (effective + s) if effective > 0 else 0.0


def type_ii(hour: float) -> float:
    return interpolate(min(hour, 24), *zip(*TYPE_II, strict=True))


def unit_hydrograph(lag_h: float, step_h: float) -> list[float]:
    """Share of the runoff volume released in each step: the exact area under the triangle over that step."""
    peak = step_h / 2 + lag_h
    base = 2.67 * peak

    def area(t: float) -> float:
        return t * t / (peak * base) if t <= peak else 1 - (base - t) ** 2 / ((base - peak) * base)

    n = min(ceil(base / step_h), UH_ROWS)
    edges = [area(min(i * step_h, base)) for i in range(n + 1)]
    return [b - a for a, b in pairwise(edges)]


def hydrograph(rain_in: float, cn: float, tc_h: float, acres: float, step_h: float, ia_ratio: float) -> list[float]:
    """Flow in cfs at the end of each step, starting with zero at time zero."""
    weights = unit_hydrograph(0.6 * tc_h, step_h)
    flow = [0.0] * (STEPS + 1)
    before = 0.0
    for i in range(1, STEPS + 1):
        after = runoff_in(rain_in * type_ii(i * step_h), cn, ia_ratio)
        rate = (after - before) * acres * CFS_PER_ACRE_INCH_PER_HOUR / step_h
        before = after
        for k, w in enumerate(weights):
            if i + k <= STEPS:
                flow[i + k] += rate * w
    return flow


def pond_volume(d: Design, h: float) -> float:
    """Water volume in cubic feet at depth h: a rectangular bottom with equal side slopes."""
    length, width, z = d.bottom_length, d.bottom_width, d.side_slope
    return length * width * h + (length + width) * z * h**2 + 4 / 3 * z**2 * h**3


def orifice(head: float, area: float, height: float, cd: float) -> float:
    """Head is above the invert. A partly full opening follows the 3/2 power law of a weir, matched at the crown."""
    if head <= 0:
        return 0.0
    if head >= height:
        return cd * area * sqrt(2 * GRAVITY * (head - height / 2))
    return cd * area * sqrt(GRAVITY * height) * (head / height) ** 1.5


def weir(head: float, length: float, cw: float) -> float:
    return cw * length * max(head, 0) ** 1.5


def pond_outflow(d: Design, h: float) -> float:
    if h <= 0:
        return 0.0
    elev = d.bottom_elev + h
    diameter = d.low_diameter_in / 12
    return (
        orifice(elev - d.low_invert, pi * diameter**2 / 4, diameter, d.low_cd)
        + orifice(elev - d.upper_invert, d.upper_width * d.upper_height, d.upper_height, d.upper_cd)
        + weir(elev - d.riser_crest, d.riser_length, d.riser_cw)
        + weir(elev - d.spillway_crest, d.spillway_length, d.spillway_cw)
    )


@dataclass(frozen=True)
class Routed:
    outflow: list[float]
    depth: list[float]
    storage: list[float]


def route(
    inflow: Sequence[float],
    step_s: float,
    depths: Sequence[float],
    volumes: Sequence[float],
    outflows: Sequence[float],
) -> Routed:
    """Level-pool (Modified Puls) routing from an empty pond."""
    indication = [2 * s / step_s + o for s, o in zip(volumes, outflows, strict=True)]
    out, depth, storage = [outflows[0]], [depths[0]], [volumes[0]]
    for i1, i2 in pairwise(inflow):
        right = i1 + i2 + 2 * storage[-1] / step_s - out[-1]
        o = interpolate(right, indication, outflows)
        out.append(o)
        depth.append(interpolate(right, indication, depths))
        storage.append((right - o) * step_s / 2)
    return Routed(out, depth, storage)


def graphical_peak(rain_in: float, cn: float, tc_h: float, acres: float, ia_ratio: float = 0.2) -> float:
    """TR-55 chapter 4 peak discharge in cfs, Type II, no ponds or swamps."""
    ratio = min(max(ia_ratio * retention_in(cn) / rain_in, 0.1), 0.5)
    x = log10(tc_h)
    unit_peaks = [10 ** (c0 + c1 * x + c2 * x * x) for _, c0, c1, c2 in UNIT_PEAK_TYPE_II]
    unit_peak = interpolate(ratio, [row[0] for row in UNIT_PEAK_TYPE_II], unit_peaks)
    return unit_peak * acres / 640 * runoff_in(rain_in, cn, ia_ratio)


def storage_ratio(outflow_ratio: float) -> float:
    """TR-55 chapter 6: storage over runoff volume for a given peak outflow over peak inflow, Type II."""
    return sum(c * outflow_ratio**k for k, c in enumerate(STORAGE_TYPE_II))


@dataclass(frozen=True)
class StormResult:
    pre: list[float]
    post: list[float]
    routed: Routed
    pre_runoff_in: float
    post_runoff_in: float


@dataclass(frozen=True)
class Result:
    cn_pre: float
    cn_post: float
    depths: list[float]
    volumes: list[float]
    outflows: list[float]
    storms: list[StormResult]


def calculate(
    d: Design,
    volume: Callable[[Design, float], float] = pond_volume,
    outflow: Callable[[Design, float], float] = pond_outflow,
) -> Result:
    cn_pre, cn_post = composite_cn(d.pre_cover), composite_cn(d.post_cover)
    depths = [(d.top_elev - d.bottom_elev) * i / STAGES for i in range(STAGES + 1)]
    volumes = [volume(d, h) for h in depths]
    outflows = [outflow(d, h) for h in depths]
    storms = []
    for rain in d.rain_in:
        pre = hydrograph(rain, cn_pre, d.tc_pre_h, d.site_acres, d.step_h, d.ia_ratio)
        post = hydrograph(rain, cn_post, d.tc_post_h, d.site_acres, d.step_h, d.ia_ratio)
        routed = route(post, d.step_h * 3600, depths, volumes, outflows)
        storms.append(
            StormResult(pre, post, routed, runoff_in(rain, cn_pre, d.ia_ratio), runoff_in(rain, cn_post, d.ia_ratio))
        )
    return Result(cn_pre, cn_post, depths, volumes, outflows, storms)
