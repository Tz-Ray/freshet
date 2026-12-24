"""Changes inputs in the generated workbook, recalculates it, and compares it with the reference calculation."""

from dataclasses import fields, replace
from functools import cache
from math import isclose

import pytest
from engines import SOFFICE, Formualizer, IronCalc, LibreOffice

from freshet_pond.design import STAGES, STEPS, STORMS, Cover, Design
from freshet_pond.layout import SCALARS
from freshet_pond.reference import ACRE, calculate, graphical_peak, storage_ratio
from freshet_pond.workbook import CRITERIA_ROW, ROW

DESIGNS = {
    "default": Design(),
    "wetter, faster, larger": replace(
        Design(), site_acres=24.5, pre_cover=(Cover("Woods, fair", "B", 24.5),),
        post_cover=(Cover("Commercial and business (85% imp.)", "B", 10.0), Cover("Meadow, mown for hay", "D", 14.5)),
        tc_pre_h=0.85, tc_post_h=0.4, rain_2_in=3.7, rain_10_in=6.1, rain_100_in=9.3,
    ),
    "another pond": replace(
        Design(), bottom_elev=412.5, top_elev=419.7, bottom_length=310, bottom_width=95, side_slope=4,
        low_invert=412.75, low_diameter_in=10, low_cd=0.62, upper_invert=414.1, upper_width=2.5, upper_height=0.75,
        upper_cd=0.58, riser_crest=416.2, riser_length=9, riser_cw=3.1, spillway_crest=417.4, spillway_length=35,
        spillway_cw=2.7, freeboard_ft=0.5,
    ),
    "every row, own curve numbers, other step": replace(
        Design(), site_acres=12, step_h=0.1, ia_ratio=0.05, tc_pre_h=2.0, tc_post_h=1.0,
        pre_cover=tuple(Cover("Brush, good", g, 2.0) for g in "ABCDAB"),
        post_cover=tuple(Cover("Woods, good", "C", 2.0, cn) for cn in (None, 88, 91, None, 95.5, 60)),
    ),
    "pond far too small": replace(Design(), bottom_length=40, bottom_width=30, riser_length=2, spillway_length=2),
    "bottom raised above the low orifice": replace(Design(), bottom_elev=100.2),
    "outlets too large for the step": replace(Design(), bottom_length=10, bottom_width=10, low_diameter_in=60),
    "drizzle, no upper opening": replace(Design(), rain_2_in=0.4, rain_10_in=0.6, rain_100_in=1.2, upper_width=0),
}  # fmt: skip


@cache
def expected(d: Design) -> dict[tuple[str, str], float | str]:
    """What the reference says each compared cell should hold."""
    r = calculate(d)
    cells: dict[tuple[str, str], float | str] = {("Inputs", "C15"): r.cn_pre, ("Inputs", "C27"): r.cn_post}
    for i in range(STAGES + 1):
        row = 7 + i
        cells |= {("Pond", f"D{row}"): r.volumes[i], ("Pond", f"J{row}"): r.outflows[i]}
        cells |= {("Pond", f"B{row}"): d.bottom_elev + r.depths[i]}

    met = True
    for i, s in enumerate(r.storms):
        pre, post, inflow, out, elev, store = ("CDCHIJ", "EFKPQR", "GHSXYZ")[i]
        for step in range(STEPS + 1):
            row = 8 + step
            cells |= {
                ("Hydrographs", f"{pre}{row}"): s.pre[step],
                ("Hydrographs", f"{post}{row}"): s.post[step],
                ("Routing", f"{inflow}{row}"): s.post[step],
                ("Routing", f"{out}{row}"): s.routed.outflow[step],
                ("Routing", f"{elev}{row}"): d.bottom_elev + s.routed.depth[step],
                ("Routing", f"{store}{row}"): s.routed.storage[step] / ACRE,
            }
        peak_pre, peak_post, peak_out = max(s.pre), max(s.post), max(s.routed.outflow)
        top = d.bottom_elev + max(s.routed.depth)
        verdicts = (peak_out <= peak_pre, d.top_elev - top >= d.freeboard_ft, top <= d.spillway_crest)
        met = met and all(verdicts)
        summary = {
            ROW["rain"]: d.rain_in[i],
            ROW["q_pre"]: s.pre_runoff_in,
            ROW["q_post"]: s.post_runoff_in,
            ROW["pre"]: peak_pre,
            ROW["post"]: peak_post,
            ROW["routed"]: peak_out,
            ROW["elev"]: top,
            ROW["needed"]: max(s.routed.storage) / ACRE,
            ROW["freeboard"]: d.top_elev - top,
            ROW["closes"]: "OK",
            **{CRITERIA_ROW + k: "PASS" if ok else "FAIL" for k, ok in enumerate(verdicts)},
        }
        cells |= {("Summary", f"{'BCD'[i]}{row}"): value for row, value in summary.items()}
        cells["Checks", f"{'BDF'[i]}14"] = graphical_peak(d.rain_in[i], r.cn_pre, d.tc_pre_h, d.site_acres, d.ia_ratio)
        cells["Checks", f"{'CEG'[i]}14"] = graphical_peak(
            d.rain_in[i], r.cn_post, d.tc_post_h, d.site_acres, d.ia_ratio
        )
        ratio = storage_ratio(peak_out / peak_post) if peak_post else storage_ratio(0)
        cells["Checks", f"{'BCD'[i]}24"] = s.post_runoff_in / 12 * d.site_acres * ratio
    if not met:
        cells["Summary", "B5"] = "FAIL"
    return cells


@pytest.fixture(scope="module", params=(Formualizer, IronCalc, LibreOffice), ids=lambda e: e.__name__)
def engine(request, workbook, tmp_path_factory):
    if request.param is LibreOffice and not SOFFICE:
        pytest.skip("LibreOffice is not installed")
    return request.param(workbook, tmp_path_factory.mktemp("engine"))


@pytest.fixture(scope="module")
def formualizer(workbook, tmp_path_factory):
    return Formualizer(workbook, tmp_path_factory.mktemp("engine"))


def agrees(got: object, want: float | str) -> bool:
    if isinstance(want, str) or not isinstance(got, int | float):
        return got == want
    return isclose(got, want, rel_tol=1e-8, abs_tol=1e-8)


def assert_agrees(engine, d: Design) -> None:
    engine.enter(d)
    wanted = expected(d)
    wrong = {key: (got, want) for key, want in wanted.items() if not agrees(got := engine.read(*key), want)}
    assert not wrong, f"{len(wrong)} of {len(wanted)} cells differ, first: {next(iter(wrong.items()))}"


@pytest.mark.parametrize("name", DESIGNS)
def test_workbook_agrees_with_the_reference(engine, name):
    assert_agrees(engine, DESIGNS[name])


@pytest.mark.parametrize(
    ("name", "check"),
    [
        ("pond far too small", "Water stays below the top of the embankment"),
        ("bottom raised above the low orifice", "Outlets lie between the bottom and the top"),
        ("outlets too large for the step", "Step is short enough for the outlets"),
    ],
)
def test_unsound_designs_are_flagged(formualizer, name, check):
    formualizer.enter(DESIGNS[name])
    results = {formualizer.read("Summary", f"F{row}"): formualizer.read("Summary", f"G{row}") for row in range(5, 14)}
    assert results[check] == "CHECK"
    assert formualizer.read("Summary", "B5") == "FAIL"


@pytest.mark.parametrize(
    "gap",
    [
        {"pre_cover": (Cover("Pasture, good", None, 14.0), Cover("Woods, good", "C", 6.0))},
        {"post_cover": (Design().post_cover[0], Cover(None, None, 3.0), *Design().post_cover[2:])},
    ],
    ids=("no soil group", "no cover"),
)
def test_an_area_that_is_not_filled_in_never_passes(engine, gap):
    """What cannot be calculated has failed no criterion, but it has not met one either."""
    engine.enter(replace(Design(), **gap))
    assert engine.read("Summary", "B5") == "FAIL"


@pytest.mark.parametrize("scalar", SCALARS, ids=lambda s: s.field)
def test_every_input_changes_the_results(formualizer, scalar):
    """Changes one input at a time. A result typed in by hand, or an input wired to nothing, fails here."""
    value = getattr(Design(), scalar.field)
    d = replace(Design(), **{scalar.field: value * (1.002 if value >= 100 else 1.5)})
    assert_agrees(formualizer, d)
    assert expected(d) != expected(Design())


def test_every_design_field_has_an_input_cell():
    covered = {s.field for s in SCALARS} | {"pre_cover", "post_cover"}
    assert covered == {f.name for f in fields(Design)}
    assert len(STORMS) == 3
