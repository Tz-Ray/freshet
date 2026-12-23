"""Cell and chart formatting."""

from collections.abc import Iterable

from openpyxl.chart import Reference, ScatterChart, Series
from openpyxl.chart.shapes import GraphicalProperties
from openpyxl.drawing.line import LineProperties
from openpyxl.formatting.rule import FormulaRule
from openpyxl.styles import Alignment, Border, Font, PatternFill, Side
from openpyxl.utils import get_column_letter as letter
from openpyxl.worksheet.worksheet import Worksheet

FONT = "Arial"
BODY = Font(name=FONT, size=10, color="191919")
BOLD = Font(name=FONT, size=10, bold=True, color="191919")
SMALL = Font(name=FONT, size=9, color="595959")
INPUT = Font(name=FONT, size=10, color="0000FF")
INPUT_FILL = PatternFill("solid", fgColor="FFF9DB")
HEAD_FILL = PatternFill("solid", fgColor="DCE6F1")
BAND_FILL = PatternFill("solid", fgColor="1F3B57")
THIN = Side(style="thin", color="BFBFBF")
BOX = Border(left=THIN, right=THIN, top=THIN, bottom=THIN)
WRAP = Alignment(vertical="top", wrap_text=True)


def put(ws: Worksheet, cell: str, value, fmt: str = "General", bold: bool = False, align: str | None = None):
    c = ws[cell]
    c.value = value
    c.number_format = fmt
    c.font = BOLD if bold else BODY
    if align:
        c.alignment = Alignment(horizontal=align)
    return c


def put_input(ws: Worksheet, cell: str, value, fmt: str = "General") -> None:
    c = put(ws, cell, value, fmt)
    c.font = INPUT
    c.fill = INPUT_FILL
    c.border = BOX


def title(ws: Worksheet, text: str, subtitle: str) -> None:
    ws["A1"].value = text
    ws["A1"].font = Font(name=FONT, size=14, bold=True, color="191919")
    ws.row_dimensions[1].height = 22
    ws["A2"].value = subtitle
    ws["A2"].font = SMALL


def band(ws: Worksheet, row: int, text: str, first: str, last: str) -> None:
    """A dark strip across the table that names the block below it."""
    for (c,) in ws.iter_cols(min_col=ws[f"{first}1"].column, max_col=ws[f"{last}1"].column, min_row=row, max_row=row):
        c.fill = BAND_FILL
    ws[f"{first}{row}"].value = text
    ws[f"{first}{row}"].font = Font(name=FONT, size=10, bold=True, color="FFFFFF")


def headers(ws: Worksheet, row: int, texts: Iterable[str], first_col: int = 1) -> None:
    for i, text in enumerate(texts):
        c = put(ws, f"{letter(first_col + i)}{row}", text, bold=True)
        c.alignment = Alignment(horizontal="center", vertical="center", wrap_text=True)
        c.fill = HEAD_FILL
        c.border = BOX


def widths(ws: Worksheet, **by_column: float) -> None:
    for column, width in by_column.items():
        ws.column_dimensions[column].width = width


def verdicts(ws: Worksheet, cells: str) -> None:
    """Colours a range of PASS/FAIL words. The word itself carries the meaning."""
    top = cells.split(":")[0]
    for words, ink, fill in ((("PASS", "OK"), "0B5C1E", "DDF3E0"), (("FAIL", "CHECK"), "8E1B1B", "FBE0E0")):
        test = "OR(" + ",".join(f'{top}="{w}"' for w in words) + ")"
        rule = FormulaRule(formula=[test], font=Font(color=ink, bold=True), fill=PatternFill("solid", bgColor=fill))
        ws.conditional_formatting.add(cells, rule)


def interpolated(x: str, k: str, xs: str, ys: str) -> str:
    """Linear interpolation between rows k and k+1 of two named columns."""
    return (
        f"INDEX({ys},{k})+(INDEX({ys},{k}+1)-INDEX({ys},{k}))*({x}-INDEX({xs},{k}))/(INDEX({xs},{k}+1)-INDEX({xs},{k}))"
    )


def line_chart(
    ws: Worksheet,
    anchor: str,
    heading: str,
    x_title: str,
    y_title: str,
    series: Iterable[tuple[str, Reference, Reference, str, bool]],
    x_range: tuple[float, float, float] | None = None,  # from, to, tick spacing
    size: tuple[float, float] = (12.6, 8.4),
) -> None:
    chart = ScatterChart()
    chart.style = 2
    chart.scatterStyle = "lineMarker"
    chart.roundedCorners = False
    chart.title, chart.x_axis.title, chart.y_axis.title = heading, x_title, y_title
    for part in (chart.title, chart.x_axis.title, chart.y_axis.title):
        part.overlay = False
    chart.x_axis.delete = chart.y_axis.delete = False
    chart.x_axis.axPos = "b"  # openpyxl puts both axes on the left, which some programs take literally
    chart.x_axis.majorGridlines = None
    chart.y_axis.majorGridlines.spPr = GraphicalProperties(ln=_line("E3E3E3", 9525))
    chart.x_axis.number_format = chart.y_axis.number_format = "General"
    if x_range:
        chart.x_axis.scaling.min, chart.x_axis.scaling.max, chart.x_axis.majorUnit = x_range
    count = 0
    for name, xs, ys, colour, dashed in series:
        s = Series(ys, xs, title=name)
        s.marker.symbol = "none"
        s.smooth = False
        s.graphicalProperties.line = _line(colour, 25400, "sysDash" if dashed else None)
        chart.series.append(s)
        count += 1
    if count > 1:
        chart.legend.position = "b"
        chart.legend.overlay = False
    else:
        chart.legend = None
    chart.width, chart.height = size
    ws.add_chart(chart, anchor)


def _line(colour: str, width: int, dash: str | None = None) -> LineProperties:
    return LineProperties(w=width, solidFill=colour, prstDash=dash)


def column(ws: Worksheet, col: str, first: int, last: int) -> Reference:
    return Reference(ws, range_string=f"'{ws.title}'!${col}${first}:${col}${last}")
