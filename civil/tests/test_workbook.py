"""The workbook's structure: formulas where results belong, inputs that look and behave like inputs, no errors."""

import re

import openpyxl
import pytest

from freshet_pond.design import Design
from freshet_pond.layout import COVER_ROWS, POST_COVER_ROW, PRE_COVER_ROW, SCALARS, input_cells
from freshet_pond.style import INPUT_FILL
from freshet_pond.tables import CURVE_NUMBERS, STORAGE_TYPE_II, TYPE_II, UNIT_PEAK_TYPE_II

CALCULATED = ("Summary", "Rainfall", "Unit hydrograph", "Runoff", "Hydrographs", "Pond", "Routing", "Checks")
COUNTERS = {("Rainfall", "A8"): 0, ("Unit hydrograph", "A14"): 1}  # where a column of step numbers starts

# Every number a formula may contain, and why.
CONSTANTS = {
    "0", "1", "2", "3", "4", "0.5", "1.5",  # exponents, halves, the 4/3 of the pond volume
    "10", "1000",  # S = 1000/CN - 10, and powers of ten
    "12", "3600", "43560", "640",  # inches, seconds, square feet per acre, acres per square mile
    "32.2", "64.4",  # g and 2g
    "0.6", "2.67",  # lag = 0.6 Tc, Tb = 2.67 Tp
    "24",  # hours in the storm
    "22", "5", "60", "80",  # last rows of the Type II, F-1 and pond tables, and rows of the unit hydrograph table
    "61", "7",  # the pond table's last index and its first row
    "0.1", "0.25", "0.001", "0.005", "0.000001", "0.99999", "30", "98",  # limits used by the checks
}  # fmt: skip


@pytest.fixture(scope="module")
def formulas(workbook):
    return openpyxl.load_workbook(workbook)


@pytest.fixture(scope="module")
def values(workbook):
    return openpyxl.load_workbook(workbook, data_only=True)


def cells(book, *sheets):
    for name in sheets or book.sheetnames:
        for row in book[name].iter_rows():
            yield from ((name, c.coordinate, c.value) for c in row if c.value is not None)


def is_formula(value) -> bool:
    return isinstance(value, str) and value.startswith("=")


def test_no_cell_holds_an_error_and_every_formula_has_a_stored_value(formulas, values):
    count = 0
    for sheet, at, formula in cells(formulas):
        if is_formula(formula):
            count += 1
            value = values[sheet][at].value
            assert value is not None, f"{sheet}!{at} was not calculated"
            assert not str(value).startswith("#"), f"{sheet}!{at} = {value}"
    assert count > 40_000


def test_the_default_design_passes(values):
    assert values["Summary"]["B5"].value == "PASS"
    assert {values["Summary"][f"G{row}"].value for row in range(5, 14)} == {"OK"}


def test_calculation_sheets_hold_no_typed_numbers(formulas):
    typed = {(s, at): v for s, at, v in cells(formulas, *CALCULATED) if isinstance(v, int | float)}
    assert typed == COUNTERS


def test_the_only_numbers_on_the_inputs_sheet_are_the_inputs(formulas):
    typed = {at: v for _, at, v in cells(formulas, "Inputs") if isinstance(v, int | float)}
    assert typed == {at: v for at, v in input_cells(Design()).items() if isinstance(v, int | float)}


def test_formulas_contain_only_known_constants(formulas):
    for sheet, at, formula in cells(formulas, "Inputs", *CALCULATED):
        if is_formula(formula):
            bare = re.sub(r'"[^"]*"|\'[^\']*\'!', "", formula)
            bare = re.sub(r"\$?[A-Za-z_][A-Za-z_0-9]*(\$?\d+)?!?", "", bare)
            unknown = set(re.findall(r"\d+(?:\.\d+)?", bare)) - CONSTANTS
            assert not unknown, f"{sheet}!{at} contains {unknown}: {formula}"


def test_published_tables_are_copied_unchanged(formulas):
    ws = formulas["Tables"]
    for row, (cover, numbers) in enumerate(CURVE_NUMBERS.items(), 6):
        assert tuple(ws.cell(row, c).value for c in range(1, 6)) == (cover, *numbers)
    assert [(ws.cell(r, 7).value, ws.cell(r, 8).value) for r in range(6, 6 + len(TYPE_II))] == list(TYPE_II)
    assert [tuple(ws.cell(r, c).value for c in range(10, 14)) for r in range(6, 12)] == list(UNIT_PEAK_TYPE_II)
    assert tuple(ws.cell(16, c).value for c in range(10, 14)) == STORAGE_TYPE_II


def test_exactly_the_input_cells_are_marked_and_validated(formulas):
    ws = formulas["Inputs"]
    wanted = set(input_cells(Design()))
    marked = {c.coordinate for row in ws.iter_rows() for c in row if c.fill.fgColor.rgb == INPUT_FILL.fgColor.rgb}
    assert marked == wanted
    validated = {
        f"{openpyxl.utils.get_column_letter(col)}{row}"
        for rule in ws.data_validations.dataValidation
        for r in rule.sqref.ranges
        for row, col in r.cells
    }
    assert validated == wanted
    for name in CALCULATED:
        fills = {c.fill.fgColor.rgb for row in formulas[name].iter_rows() for c in row}
        assert INPUT_FILL.fgColor.rgb not in fills


def test_every_scalar_input_has_a_unit_and_a_name(formulas):
    for s in SCALARS:
        assert formulas["Inputs"][f"B{s.cell[1:]}"].value == s.unit
        assert formulas.defined_names[s.name].attr_text == f"'Inputs'!$C${s.cell[1:]}"
    assert POST_COVER_ROW > PRE_COVER_ROW + COVER_ROWS


def test_excel_limits_are_respected(formulas):
    """Excel offers to repair a file that breaks these."""
    for ws in formulas:
        assert len(ws.title) <= 31
        for rule in ws.data_validations.dataValidation:
            assert len(rule.errorTitle or "") <= 32
            assert len(rule.error or "") <= 255
        for _, at, value in cells(formulas, ws.title):
            assert len(str(value)) <= 8192, at


def test_charts_are_present(formulas):
    assert {ws.title: len(ws._charts) for ws in formulas if ws._charts} == {"Summary": 4, "Pond": 3}


def test_notes_state_what_the_workbook_is_not(formulas):
    text = " ".join(str(v) for _, _, v in cells(formulas, "Notes"))
    for phrase in ("not sealed engineering", "invented", "illustrative", "NOAA Atlas 14"):
        assert phrase in text
