"""Builds the workbook. Python writes inputs, published tables and formulas; the spreadsheet does the arithmetic."""

from collections.abc import Iterable
from pathlib import Path

import formualizer
from openpyxl import Workbook
from openpyxl.chart import Reference
from openpyxl.utils import get_column_letter as letter
from openpyxl.workbook.defined_name import DefinedName
from openpyxl.worksheet.datavalidation import DataValidation
from openpyxl.worksheet.pagebreak import Break
from openpyxl.worksheet.worksheet import Worksheet

from freshet_pond.design import COVER_ROWS, STAGES, STEPS, STORMS, UH_ROWS, Design
from freshet_pond.layout import POST_COVER_ROW, PRE_COVER_ROW, SCALARS, Value, input_cells
from freshet_pond.notes import NOTES
from freshet_pond.style import (
    SMALL,
    WRAP,
    band,
    column,
    headers,
    interpolated,
    line_chart,
    put,
    put_input,
    title,
    verdicts,
    widths,
)
from freshet_pond.tables import CURVE_NUMBERS, SOIL_GROUPS, STORAGE_TYPE_II, TYPE_II, UNIT_PEAK_TYPE_II

# Series colours: one per condition, and one blue ramp for the three storms.
PRE, POST, ROUTED = "00B894", "F47230", "257DE0"
STORM_RAMP = ("84B9F3", "257DE0", "0E3D7E")

FIRST = 8  # first data row on every time-series sheet, so that one row is one moment on all of them
LAST = FIRST + STEPS
POND_FIRST = 7
POND_LAST = POND_FIRST + STAGES
UH_FIRST = 14
UH_LAST = UH_FIRST + UH_ROWS - 1
RAIN = ("Rain_2", "Rain_10", "Rain_100")
SUMMARY_COLUMNS = ("B", "C", "D")
RESULT_KEYS = ("rain", "q_pre", "q_post", "pre", "post", "routed", "share", "time", "elev", "depth", "needed", "available",
               "freeboard", "spill")  # fmt: skip
BALANCE_KEYS = ("runoff", "inflow", "outflow", "left", "in_error", "out_error", "closes")
ROW = {k: i for i, k in enumerate(RESULT_KEYS, 9)} | {k: i for i, k in enumerate(BALANCE_KEYS, 30)}
CRITERIA_ROW = 25


class Builder:
    def __init__(self, design: Design) -> None:
        self.design = design
        self.book = Workbook()
        self.book.remove(self.book.active)
        names = ("Summary", "Inputs", "Tables", "Rainfall", "Unit hydrograph", "Runoff", "Hydrographs", "Pond",
                 "Routing", "Checks", "Notes")  # fmt: skip
        self.sheets = {n: self.book.create_sheet(n) for n in names}

    def name(self, name: str, sheet: str, ref: str) -> None:
        self.book.defined_names[name] = DefinedName(name, attr_text=f"'{sheet}'!{ref}")

    def build(self) -> Workbook:
        self.inputs()
        self.tables()
        self.rainfall()
        self.unit_hydrograph()
        self.runoff()
        self.hydrographs()
        self.pond()
        self.routing()
        self.checks()
        self.summary()
        self.notes()
        self.page_setup()
        self.book.calculation.fullCalcOnLoad = True
        return self.book

    def inputs(self) -> None:
        ws = self.sheets["Inputs"]
        title(
            ws, "Inputs", "Change the yellow cells. Everything else in the workbook is a formula or a published table."
        )
        widths(ws, A=40, B=11, C=13, D=13, E=11, F=54)
        values = input_cells(self.design)
        formats = {"in": "0.00", "ft": "0.00", "h": "0.00", "ac": "0.00"}

        for row, text in ((4, "Site"), (31, "Timing"), (36, "Rainfall"), (41, "Pond"), (48, "Outlets"),
                          (63, "Criteria and calculation settings")):  # fmt: skip
            band(ws, row, text, "A", "F")
        for s in SCALARS:
            row = s.cell[1:]
            put(ws, f"A{row}", s.label)
            put(ws, f"B{row}", s.unit, align="center")
            put_input(ws, s.cell, values[s.cell], formats.get(s.unit, "0.00##"))
            put(ws, f"F{row}", s.note).font = SMALL
            self.name(s.name, "Inputs", f"$C${row}")
            low, high = s.limits
            rule = DataValidation(type="decimal", operator="between", formula1=low, formula2=high, allow_blank=False)
            rule.errorTitle = "Outside the allowed range"
            rule.error = f"{s.label}: enter a number from {low} to {high}."
            ws.add_data_validation(rule)
            rule.add(s.cell)

        self.cover_table(ws, "Land cover before development", PRE_COVER_ROW, "pre", values)
        self.cover_table(ws, "Land cover after development", POST_COVER_ROW, "post", values)

        put(ws, "A34", "Watershed lag = 0.6 Tc, pre and post")
        put(ws, "B34", "h", align="center")
        put(ws, "C34", "=0.6*Tc_pre", "0.000")
        put(ws, "D34", "=0.6*Tc_post", "0.000")
        self.name("Lag_pre", "Inputs", "$C$34")
        self.name("Lag_post", "Inputs", "$D$34")
        ws.freeze_panes = "A4"

    def cover_table(self, ws: Worksheet, text: str, first: int, when: str, values: dict[str, Value]) -> None:
        band(ws, first - 2, text, "A", "F")
        headers(ws, first - 1, ("Cover", "Soil group", "CN (TR-55)", "CN override", "Area (ac)", "Notes"))
        last = first + COVER_ROWS - 1
        for row in range(first, last + 1):
            put_input(ws, f"A{row}", values[f"A{row}"])
            put_input(ws, f"B{row}", values[f"B{row}"])
            lookup = f"INDEX(CN_table,MATCH(A{row},CN_covers,0),MATCH(B{row},CN_groups,0))"
            # An area without a cover must not count as land that never lets water run off.
            missing = f"IF(E{row}>0,NA(),0)"
            put(ws, f"C{row}", f"=IF(D{row}>0,D{row},IF(ISTEXT(A{row}),{lookup},{missing}))", "0;;")
            put_input(ws, f"D{row}", values[f"D{row}"], "0")
            put_input(ws, f"E{row}", values[f"E{row}"], "0.00")
        put(ws, f"F{first}", "Pick a cover and soil group, or type a CN in the override column.").font = SMALL
        covers = DataValidation(type="list", formula1="CN_covers", allow_blank=True)
        groups = DataValidation(type="list", formula1='"A,B,C,D"', allow_blank=True)
        numbers = DataValidation(type="decimal", operator="between", formula1="30", formula2="98", allow_blank=True)
        areas = DataValidation(type="decimal", operator="greaterThanOrEqual", formula1="0", allow_blank=True)
        for rule, col in ((covers, "A"), (groups, "B"), (numbers, "D"), (areas, "E")):
            ws.add_data_validation(rule)
            rule.add(f"{col}{first}:{col}{last}")

        cn, area = f"C{first}:C{last}", f"E{first}:E{last}"
        rows = (
            (f"Composite CN, {when}", "-", f"=SUMPRODUCT({cn},{area})/SUM({area})", "0.0", f"CN_{when}"),
            (f"Retention S = 1000/CN - 10, {when}", "in", f"=1000/CN_{when}-10", "0.000", f"S_{when}"),
            (f"Initial abstraction Ia, {when}", "in", f"=Ia_ratio*S_{when}", "0.000", f"Ia_{when}"),
        )
        for row, (label, unit, formula, fmt, name) in enumerate(rows, last + 1):
            put(ws, f"A{row}", label, bold=True)
            put(ws, f"B{row}", unit, align="center")
            put(ws, f"C{row}", formula, fmt, bold=True)
            self.name(name, "Inputs", f"$C${row}")
        put(ws, f"D{last + 1}", "Total area", bold=True, align="right")
        put(ws, f"E{last + 1}", f"=SUM({area})", "0.00", bold=True)
        self.name(f"Cover_acres_{when}", "Inputs", f"$E${last + 1}")

    def tables(self) -> None:
        ws = self.sheets["Tables"]
        title(ws, "Published tables", "Copied from the sources named above each table. Not inputs.")
        widths(ws, A=40, B=7, C=7, D=7, E=7, F=3, G=10, H=12, I=3, J=10, K=10, L=10, M=10)

        band(ws, 4, "Curve numbers, TR-55 (1986) tables 2-2a to 2-2c", "A", "E")
        headers(ws, 5, ("Cover", *SOIL_GROUPS))
        for row, (cover, numbers) in enumerate(CURVE_NUMBERS.items(), 6):
            put(ws, f"A{row}", cover)
            for col, cn in zip("BCDE", numbers, strict=True):
                put(ws, f"{col}{row}", cn, "0", align="center")
        last = 5 + len(CURVE_NUMBERS)
        self.name("CN_covers", "Tables", f"$A$6:$A${last}")
        self.name("CN_groups", "Tables", "$B$5:$E$5")
        self.name("CN_table", "Tables", f"$B$6:$E${last}")

        band(ws, 4, "Type II rainfall, 24 h", "G", "H")
        headers(ws, 5, ("Hour", "Fraction"), 7)
        for row, (hour, fraction) in enumerate(TYPE_II, 6):
            put(ws, f"G{row}", hour, "0.00")
            put(ws, f"H{row}", fraction, "0.000")
        last = 5 + len(TYPE_II)
        self.name("TypeII_hour", "Tables", f"$G$6:$G${last}")
        self.name("TypeII_fraction", "Tables", f"$H$6:$H${last}")
        put(ws, f"G{last + 1}", "Chow, Maidment and Mays (1988), table 14.4.1").font = SMALL

        band(ws, 4, "Unit peak discharge, Type II, TR-55 table F-1", "J", "M")
        headers(ws, 5, ("Ia/P", "C0", "C1", "C2"), 10)
        for row, values in enumerate(UNIT_PEAK_TYPE_II, 6):
            for col, value in zip("JKLM", values, strict=True):
                put(ws, f"{col}{row}", value, "0.00" if col == "J" else "0.00000")
        last = 5 + len(UNIT_PEAK_TYPE_II)
        for name, col in (("F1_ratio", "J"), ("F1_C0", "K"), ("F1_C1", "L"), ("F1_C2", "M")):
            self.name(name, "Tables", f"${col}$6:${col}${last}")

        band(ws, 14, "Detention storage, Type II, TR-55 table F-2", "J", "M")
        headers(ws, 15, ("C0", "C1", "C2", "C3"), 10)
        for i, (col, value) in enumerate(zip("JKLM", STORAGE_TYPE_II, strict=True)):
            put(ws, f"{col}16", value, "0.000")
            self.name(f"F2_C{i}", "Tables", f"${col}$16")
        ws.freeze_panes = "A6"

    def time_series(self, sheet: str, text: str, subtitle: str) -> Worksheet:
        """A sheet with step and time in columns A and B, on the rows shared by all time series."""
        ws = self.sheets[sheet]
        title(ws, text, subtitle)
        widths(ws, A=7, B=9)
        headers(ws, FIRST - 1, ("Step", "Time (h)"))
        for row in range(FIRST, LAST + 1):
            if sheet == "Rainfall":
                put(ws, f"A{row}", 0 if row == FIRST else f"=A{row - 1}+1", "0")
                put(ws, f"B{row}", f"=A{row}*Step_h", "0.00")
            else:
                put(ws, f"A{row}", f"=Rainfall!A{row}", "0")
                put(ws, f"B{row}", f"=Rainfall!B{row}", "0.00")
        ws.freeze_panes = f"C{FIRST}"
        ws.print_title_rows = f"{FIRST - 3}:{FIRST - 1}"
        return ws

    def rainfall(self) -> None:
        ws = self.time_series(
            "Rainfall", "Design storms", "NRCS Type II distribution, interpolated linearly to the calculation step."
        )
        widths(ws, C=11, D=13, E=13, F=13, G=13)
        headers(ws, FIRST - 1, ("Table row", "Fraction fallen", *(f"{s} rain (in)" for s in STORMS)), 3)
        ws.row_dimensions[FIRST - 1].height = 28
        for r in range(FIRST, LAST + 1):
            put(ws, f"C{r}", f"=MIN(MATCH(MIN(B{r},24),TypeII_hour,1),{len(TYPE_II) - 1})", "0")
            put(ws, f"D{r}", "=" + interpolated(f"MIN(B{r},24)", f"C{r}", "TypeII_hour", "TypeII_fraction"), "0.0000")
            for col, name in zip("EFG", RAIN, strict=True):
                put(ws, f"{col}{r}", f"={name}*$D{r}", "0.000")

    def unit_hydrograph(self) -> None:
        ws = self.sheets["Unit hydrograph"]
        title(ws, "SCS triangular unit hydrographs", "Flow from 1 inch of runoff released during one calculation step.")
        widths(ws, A=30, B=14, C=14, D=14, E=14, F=14, G=14, H=14, I=14)
        headers(ws, 4, ("Quantity", "Pre", "Post", "Unit"))
        rows = (
            ("Lag", "=Lag_{0}", "h", "0.000", None),
            ("Time to peak Tp = D/2 + lag", "=Step_h/2+{1}5", "h", "0.000", "Tp_{0}"),
            ("Base time Tb = 2.67 Tp", "=2.67*{1}6", "h", "0.000", "Tb_{0}"),
            ("Peak flow qp = 2 V / Tb", "=2*Site_acres*43560/12/3600/{1}7", "cfs/in", "0.0", None),
            ("Peak rate factor qp Tp / A", "={1}8*{1}6/(Site_acres/640)", "-", "0.0", None),
            ("Volume under the ordinates", "=SUM({2}{3}:{2}{4})", "in", "0.0000", "UH_sum_{0}"),
        )
        for row, (label, formula, unit, fmt, name) in enumerate(rows, 5):
            put(ws, f"A{row}", label)
            put(ws, f"D{row}", unit, align="center")
            for col, when, share in (("B", "pre", "D"), ("C", "post", "F")):
                put(ws, f"{col}{row}", formula.format(when, col, share, UH_FIRST, UH_LAST), fmt)
                if name:
                    self.name(name.format(when), "Unit hydrograph", f"${col}${row}")

        band(ws, UH_FIRST - 2, "Ordinates", "A", "I")
        headers(ws, UH_FIRST - 1, (
            "Step", "End of step (h)", "Pre: area so far", "Pre: share", "Post: area so far", "Post: share",
            "Row from the end", "Pre, reversed (cfs/in)", "Post, reversed (cfs/in)",
        ))  # fmt: skip
        ws.row_dimensions[UH_FIRST - 1].height = 28
        for r in range(UH_FIRST, UH_LAST + 1):
            first = r == UH_FIRST
            put(ws, f"A{r}", 1 if first else f"=A{r - 1}+1", "0", align="center")
            put(ws, f"B{r}", f"=A{r}*Step_h", "0.00")
            for area, share, tp, tb in (("C", "D", "Tp_pre", "Tb_pre"), ("E", "F", "Tp_post", "Tb_post")):
                put(ws, f"{area}{r}",
                    f"=IF(B{r}<={tp},B{r}^2/({tp}*{tb}),IF(B{r}<{tb},1-({tb}-B{r})^2/(({tb}-{tp})*{tb}),1))",
                    "0.0000")  # fmt: skip
                put(ws, f"{share}{r}", f"={area}{r}" if first else f"={area}{r}-{area}{r - 1}", "0.0000")
            put(ws, f"G{r}", f"={UH_ROWS}+1-A{r}", "0", align="center")
            for col, share in (("H", "D"), ("I", "F")):
                source = f"INDEX(${share}${UH_FIRST}:${share}${UH_LAST},$G{r})"
                put(ws, f"{col}{r}", f"={source}*Site_acres*43560/12/3600/Step_h", "0.00")
        note = put(ws, "E5", "The last two columns list the ordinates backwards, so that one SUMPRODUCT on the "
                             "Hydrographs sheet pairs the newest runoff with the first ordinate.")  # fmt: skip
        note.alignment = WRAP
        ws.merge_cells("E5:I7")
        ws.freeze_panes = f"A{UH_FIRST}"

    def runoff(self) -> None:
        ws = self.time_series(
            "Runoff",
            "Runoff depth",
            "Curve-number runoff from cumulative rain: Q = (P - Ia)^2 / (P - Ia + S) once P exceeds Ia.",
        )
        headers(ws, FIRST - 1, ("Pre, total (in)", "Pre, step (in)", "Post, total (in)", "Post, step (in)") * 3, 3)
        ws.row_dimensions[FIRST - 1].height = 28
        for i, (storm, rain) in enumerate(zip(STORMS, "EFG", strict=True)):
            cols = [letter(3 + 4 * i + j) for j in range(4)]
            band(ws, FIRST - 2, storm, cols[0], cols[3])
            for c in cols:
                ws.column_dimensions[c].width = 11
            for r in range(FIRST, LAST + 1):
                for when, total, step in (("pre", *cols[:2]), ("post", *cols[2:])):
                    p, ia, s = f"Rainfall!{rain}{r}", f"Ia_{when}", f"S_{when}"
                    put(ws, f"{total}{r}", f"=IF({p}<={ia},0,({p}-{ia})^2/({p}-{ia}+{s}))", "0.0000")
                    put(ws, f"{step}{r}", f"={total}{r}" if r == FIRST else f"={total}{r}-{total}{r - 1}", "0.0000")

    def hydrographs(self) -> None:
        ws = self.time_series(
            "Hydrographs", "Hydrographs entering the pond site",
            "Each flow is the sum of recent runoff steps times the unit hydrograph ordinates (convolution).",
        )  # fmt: skip
        headers(ws, FIRST - 1, ("Pre (cfs)", "Post (cfs)") * 3, 3)
        for i, storm in enumerate(STORMS):
            pre, post = letter(3 + 2 * i), letter(4 + 2 * i)
            band(ws, FIRST - 2, storm, pre, post)
            for col, step, unit in ((pre, letter(4 + 4 * i), "H"), (post, letter(6 + 4 * i), "I")):
                ws.column_dimensions[col].width = 12
                for r in range(FIRST, LAST + 1):
                    top = max(FIRST, r - UH_ROWS + 1)
                    weights = f"'Unit hydrograph'!${unit}${UH_LAST - (r - top)}:${unit}${UH_LAST}"
                    put(ws, f"{col}{r}", f"=SUMPRODUCT(Runoff!{step}{top}:{step}{r},{weights})", "0.00")

    def pond(self) -> None:
        ws = self.sheets["Pond"]
        title(
            ws,
            "Stage, storage and discharge",
            "Outflow is the sum of the four outlets. Tailwater and the outlet pipe are not modelled.",
        )
        widths(ws, A=8, B=11, C=12, D=12, E=14, F=12, G=12, H=12, I=12, J=12, K=14)
        band(ws, POND_FIRST - 2, "Geometry", "A", "E")
        band(ws, POND_FIRST - 2, "Discharge (cfs)", "F", "J")
        band(ws, POND_FIRST - 2, "Routing", "K", "K")
        headers(ws, POND_FIRST - 1, (
            "Depth (ft)", "Elevation (ft)", "Surface (ft²)", "Storage (ft³)", "Storage (ac-ft)", "Low-flow orifice",
            "Upper opening", "Riser rim", "Spillway", "Total", "2S/Δt + O (cfs)",
        ))  # fmt: skip
        ws.row_dimensions[POND_FIRST - 1].height = 28
        for r in range(POND_FIRST, POND_LAST + 1):
            put(ws, f"A{r}", f"=(Top_elev-Bottom_elev)*(ROW()-{POND_FIRST})/{STAGES}", "0.00")
            put(ws, f"B{r}", f"=Bottom_elev+A{r}", "0.00")
            put(ws, f"C{r}", f"=(Bottom_length+2*Side_slope*A{r})*(Bottom_width+2*Side_slope*A{r})", "#,##0")
            put(ws, f"D{r}",
                f"=Bottom_length*Bottom_width*A{r}+(Bottom_length+Bottom_width)*Side_slope*A{r}^2+4/3*Side_slope^2*A{r}^3",
                "#,##0")  # fmt: skip
            put(ws, f"E{r}", f"=D{r}/43560", "0.000")
            low = self.orifice(f"(B{r}-Low_invert)", "(PI()*(Low_diameter/12)^2/4)", "(Low_diameter/12)", "Low_Cd")
            upper = self.orifice(f"(B{r}-Upper_invert)", "(Upper_width*Upper_height)", "Upper_height", "Upper_Cd")
            put(ws, f"F{r}", low, "0.00")
            put(ws, f"G{r}", upper, "0.00")
            put(ws, f"H{r}", f"=Riser_Cw*Riser_length*MAX(B{r}-Riser_crest,0)^1.5", "0.00")
            put(ws, f"I{r}", f"=Spillway_Cw*Spillway_length*MAX(B{r}-Spillway_crest,0)^1.5", "0.00")
            put(ws, f"J{r}", f"=IF(A{r}>0,SUM(F{r}:I{r}),0)", "0.00")
            put(ws, f"K{r}", f"=2*D{r}/(Step_h*3600)+J{r}", "0.00")
        for name, col in (("Pond_elev", "B"), ("Pond_storage", "D"), ("Pond_outflow", "J"), ("Pond_indication", "K")):
            self.name(name, "Pond", f"${col}${POND_FIRST}:${col}${POND_LAST}")
        ws.freeze_panes = f"C{POND_FIRST}"
        ws.print_title_rows = f"{POND_FIRST - 2}:{POND_FIRST - 1}"
        ws.print_area = f"A1:T{POND_LAST}"  # the table and the charts beside it

        def ref(col: str) -> Reference:
            return column(ws, col, POND_FIRST, POND_LAST)

        line_chart(ws, "M5", "Stage and storage", "Storage (ac-ft)", "Elevation (ft)",
                   [("Storage", ref("E"), ref("B"), ROUTED, False)])  # fmt: skip
        line_chart(ws, "M23", "Stage and discharge", "Total outflow (cfs)", "Elevation (ft)",
                   [("Outflow", ref("J"), ref("B"), ROUTED, False)])  # fmt: skip
        line_chart(ws, "M41", "Storage indication curve", "2S/Δt + O (cfs)", "Outflow (cfs)",
                   [("Outflow", ref("K"), ref("J"), ROUTED, False)])  # fmt: skip

    @staticmethod
    def orifice(head: str, area: str, height: str, cd: str) -> str:
        full = f"{cd}*{area}*SQRT(64.4*({head}-{height}/2))"
        partial = f"{cd}*{area}*SQRT(32.2*{height})*({head}/{height})^1.5"
        return f"=IF({head}<=0,0,IF({head}>={height},{full},{partial}))"

    def routing(self) -> None:
        ws = self.time_series(
            "Routing", "Modified Puls routing",
            "(2S/Δt + O) at the end of a step = inflows at both ends + (2S/Δt - O) at its start. The pond starts empty.",
        )  # fmt: skip
        block = ("Inflow (cfs)", "I1 + I2 (cfs)", "2S/Δt - O (cfs)", "2S/Δt + O (cfs)", "Pond row", "Outflow (cfs)",
                 "Elevation (ft)", "Storage (ac-ft)")  # fmt: skip
        headers(ws, FIRST - 1, block * 3, 3)
        ws.row_dimensions[FIRST - 1].height = 28
        for i, storm in enumerate(STORMS):
            cols = [letter(3 + len(block) * i + j) for j in range(len(block))]
            inflow, pair, minus, plus, k, out, elev, storage = cols
            band(ws, FIRST - 2, storm, inflow, storage)
            for c in cols:
                ws.column_dimensions[c].width = 11
            source = letter(4 + 2 * i)
            for r in range(FIRST, LAST + 1):
                put(ws, f"{inflow}{r}", f"=Hydrographs!{source}{r}", "0.00")
                if r == FIRST:
                    put(ws, f"{plus}{r}", "=INDEX(Pond_indication,1)", "0.00")
                else:
                    put(ws, f"{pair}{r}", f"={inflow}{r - 1}+{inflow}{r}", "0.00")
                    put(ws, f"{plus}{r}", f"={pair}{r}+{minus}{r - 1}", "0.00")
                put(ws, f"{minus}{r}", f"={plus}{r}-2*{out}{r}", "0.00")
                put(ws, f"{k}{r}", f"=MIN(MATCH(MAX({plus}{r},0),Pond_indication,1),{STAGES})", "0")
                for c, wanted in ((out, "Pond_outflow"), (elev, "Pond_elev")):
                    formula = interpolated(f"{plus}{r}", f"{k}{r}", "Pond_indication", wanted)
                    put(ws, f"{c}{r}", f"={formula}", "0.00")
                put(ws, f"{storage}{r}", f"=({plus}{r}-{out}{r})*Step_h*3600/2/43560", "0.000")

    def checks(self) -> None:
        ws = self.sheets["Checks"]
        title(
            ws,
            "Independent checks",
            "The same quantities by TR-55's hand methods. Rough agreement is expected, not equality.",
        )
        widths(ws, A=46, B=13, C=13, D=13, E=13, F=13, G=13)

        band(ws, 4, "Peak discharge by the TR-55 graphical method (chapter 4), Type II", "A", "G")
        headers(ws, 5, ("Quantity", *(f"{s} {w}" for s in STORMS for w in ("pre", "post"))))
        ws.row_dimensions[5].height = 28
        labels = ("Rain P (in)", "Runoff Q (in)", "Ia/P, held within 0.10 to 0.50", "Row in table F-1", "log10 Tc",
                  "Unit peak qu at the row above (csm/in)", "Unit peak qu at the row below (csm/in)",
                  "Unit peak qu, interpolated (csm/in)", "Graphical peak qp = qu A Q (cfs)", "Hydrograph peak (cfs)",
                  "Hydrograph over graphical")  # fmt: skip
        for row, label in enumerate(labels, 6):
            put(ws, f"A{row}", label, bold=row >= 14)
        for i in range(6):
            c, storm, when = letter(2 + i), i // 2, ("pre", "post")[i % 2]
            unit_peak = "=10^(INDEX(F1_C0,{0})+INDEX(F1_C1,{0})*{1}10+INDEX(F1_C2,{0})*{1}10^2)"
            formulas = (
                (f"={RAIN[storm]}", "0.00"),
                (f"=IF({c}6<=Ia_{when},0,({c}6-Ia_{when})^2/({c}6-Ia_{when}+S_{when}))", "0.00"),
                (f"=MIN(MAX(Ia_{when}/{c}6,0.1),0.5)", "0.000"),
                (f"=MIN(MATCH({c}8,F1_ratio,1),{len(UNIT_PEAK_TYPE_II) - 1})", "0"),
                (f"=LOG10(Tc_{when})", "0.000"),
                (unit_peak.format(f"{c}9", c), "0"),
                (unit_peak.format(f"{c}9+1", c), "0"),
                (
                    f"={c}11+({c}12-{c}11)*({c}8-INDEX(F1_ratio,{c}9))/(INDEX(F1_ratio,{c}9+1)-INDEX(F1_ratio,{c}9))",
                    "0",
                ),
                (f"={c}13*Site_acres/640*{c}7", "0.0"),
                (f"=MAX(Hydrographs!{letter(3 + i)}{FIRST}:{letter(3 + i)}{LAST})", "0.0"),
                (f"=IF({c}14=0,0,{c}15/{c}14)", "0%"),
            )
            for row, (formula, fmt) in enumerate(formulas, 6):
                put(ws, f"{c}{row}", formula, fmt, bold=row >= 14)

        band(ws, 19, "Storage by the TR-55 chapter 6 estimate, Type II", "A", "D")
        headers(ws, 20, ("Quantity", *STORMS))
        rows = (
            ("Runoff volume after development Vr (ac-ft)", "={p}7*Site_acres/12", "0.00"),
            ("Routed outflow over inflow qo/qi", f"=IF(Summary!{{s}}{ROW['post']}=0,0,Summary!{{s}}{ROW['routed']}/Summary!{{s}}{ROW['post']})", "0.00"),
            ("Vs/Vr = C0 + C1 r + C2 r^2 + C3 r^3", "=F2_C0+F2_C1*{s}22+F2_C2*{s}22^2+F2_C3*{s}22^3", "0.00"),
            ("Estimated storage Vs (ac-ft)", "={s}21*{s}23", "0.00"),
            ("Peak storage by routing (ac-ft)", f"=Summary!{{s}}{ROW['needed']}", "0.00"),
            ("Routing over estimate", "=IF({s}24=0,0,{s}25/{s}24)", "0%"),
        )  # fmt: skip
        for row, (label, formula, fmt) in enumerate(rows, 21):
            put(ws, f"A{row}", label, bold=row >= 24)
            for i, s in enumerate(SUMMARY_COLUMNS):
                put(ws, f"{s}{row}", formula.format(s=s, p=letter(3 + 2 * i)), fmt, bold=row >= 24)
        text = put(ws, "A28", "TR-55 warns that this estimate can be 25 percent off. The routed value governs. Staged outlets "
                              "hold water back until the pond is partly full and tend to need more storage than the estimate.")  # fmt: skip
        text.alignment = WRAP
        ws.merge_cells("A28:G29")

    def summary(self) -> None:
        ws = self.sheets["Summary"]
        title(ws, "Detention basin design summary",
              "Example site, not a real project. Not sealed engineering. Values update from the Inputs sheet.")  # fmt: skip
        widths(ws, A=54, B=14, C=14, D=14, E=3, F=46, G=12)
        band(ws, 4, "Overall", "A", "D")
        put(ws, "A5", "Design meets every criterion below", bold=True)

        def block(first: int, items: Iterable[tuple[str, str, str]], bold: tuple[int, ...] = ()) -> None:
            for row, (label, formula, fmt) in enumerate(items, first):
                put(ws, f"A{row}", label, bold=row in bold)
                for i, c in enumerate(SUMMARY_COLUMNS):
                    routing = ["inflow", "pair", "minus", "plus", "k", "out", "elev", "store"]
                    columns = {k: f"Routing!{letter(3 + 8 * i + j)}" for j, k in enumerate(routing)}
                    columns |= {
                        "h_pre": f"Hydrographs!{letter(3 + 2 * i)}", "h_post": f"Hydrographs!{letter(4 + 2 * i)}",
                        "r_pre": f"Runoff!{letter(3 + 4 * i)}", "r_post": f"Runoff!{letter(5 + 4 * i)}",
                    }  # fmt: skip
                    # {out} is a whole column, {out_end} its last cell, and {routed_} this storm's cell in that summary row.
                    ranges = {k: f"{v}{FIRST}:{v.split('!')[1]}{LAST}" for k, v in columns.items()}
                    ends = {f"{k}_end": f"{v}{LAST}" for k, v in columns.items()}
                    here = {f"{k}_": f"{c}{r}" for k, r in ROW.items()}
                    text = formula.format(design_rain=RAIN[i], **ranges, **ends, **here)
                    put(ws, f"{c}{row}", text, fmt, bold=row in bold, align="right")

        band(ws, 7, "Results by storm", "A", "D")
        headers(ws, 8, ("Quantity", *STORMS))
        block(ROW["rain"], (
            ("Rainfall, 24 h (in)", "={design_rain}", "0.00"),
            ("Runoff depth, pre-development (in)", "={r_pre_end}", "0.00"),
            ("Runoff depth, post-development (in)", "={r_post_end}", "0.00"),
            ("Peak flow, pre-development (cfs)", "=MAX({h_pre})", "0.0"),
            ("Peak flow, post-development, no pond (cfs)", "=MAX({h_post})", "0.0"),
            ("Peak flow, post-development, routed through the pond (cfs)", "=MAX({out})", "0.0"),
            ("Routed peak as a share of the pre-development peak", "=IF({pre_}=0,0,{routed_}/{pre_})", "0%"),
            ("Time of routed peak (h)", f"=INDEX(Routing!$B{FIRST}:$B{LAST},MATCH({{routed_}},{{out}},0))", "0.00"),
            ("Highest water elevation (ft)", "=MAX({elev})", "0.00"),
            ("Greatest depth (ft)", "={elev_}-Bottom_elev", "0.00"),
            ("Storage required (ac-ft)", "=MAX({store})", "0.00"),
            ("Storage available to the top of the embankment (ac-ft)", f"=INDEX(Pond_storage,{STAGES + 1})/43560", "0.00"),
            ("Freeboard below the top of the embankment (ft)", "=Top_elev-{elev_}", "0.00"),
            ("Peak spillway flow (cfs)", "=Spillway_Cw*Spillway_length*MAX({elev_}-Spillway_crest,0)^1.5", "0.0"),
        ), bold=(ROW["routed"], ROW["elev"], ROW["needed"], ROW["freeboard"]))  # fmt: skip

        band(ws, CRITERIA_ROW - 1, "Criteria", "A", "D")
        block(CRITERIA_ROW, (
            ("Routed peak does not exceed the pre-development peak", '=IF({routed_}<={pre_},"PASS","FAIL")', "General"),
            ("Freeboard is at least the required value", '=IF({freeboard_}>=Freeboard_min,"PASS","FAIL")', "General"),
            ("Emergency spillway stays dry", '=IF({elev_}<=Spillway_crest,"PASS","FAIL")', "General"),
        ))  # fmt: skip

        band(ws, ROW["runoff"] - 1, "Water balance", "A", "D")
        block(ROW["runoff"], (
            ("Runoff depth times area (ac-ft)", "={r_post_end}*Site_acres/12", "0.000"),
            ("Volume flowing into the pond (ac-ft)", "=SUM({h_post})*Step_h*3600/43560", "0.000"),
            ("Volume flowing out (ac-ft)", "=(SUM({out})-{out_end}/2)*Step_h*3600/43560", "0.000"),
            ("Volume left in the pond at the end (ac-ft)", "={store_end}", "0.000"),
            ("Inflow against runoff, error", "=IF({runoff_}=0,0,{inflow_}/{runoff_}-1)", "0.000%"),
            ("Outflow and remainder against inflow, error", "=IF({inflow_}=0,0,({outflow_}+{left_})/{inflow_}-1)", "0.000%"),
            ("Balance closes within 0.1%", '=IF(MAX(ABS({in_error_}),ABS({out_error_}))<=0.001,"OK","CHECK")', "General"),
        ))  # fmt: skip

        band(ws, 4, "Input checks", "F", "G")
        top_water = f"MAX(B{ROW['elev']}:D{ROW['elev']})"
        outflows = ",".join(f"Routing!{letter(8 + 8 * i)}{FIRST}:{letter(8 + 8 * i)}{LAST}" for i in range(3))
        inverts = "Low_invert,Upper_invert,Riser_crest,Spillway_crest"
        checks = (
            ("Cover areas add up to the drainage area, pre", "ABS(Cover_acres_pre-Site_acres)<0.005"),
            ("Cover areas add up to the drainage area, post", "ABS(Cover_acres_post-Site_acres)<0.005"),
            ("Curve numbers are within 30 to 98", "AND(MIN(CN_pre,CN_post)>=30,MAX(CN_pre,CN_post)<=98)"),
            ("Step is at most 0.25 Tp (NEH 630, ch. 16)", "Step_h<=0.25*MIN(Tp_pre,Tp_post)"),
            ("Unit hydrographs fit their table", "MIN(UH_sum_pre,UH_sum_post)>0.99999"),
            ("Calculation covers the whole storm", f"Rainfall!B{LAST}>=24"),
            (
                "Outlets lie between the bottom and the top",
                f"AND(MIN({inverts})>=Bottom_elev,MAX({inverts})<=Top_elev)",
            ),
            ("Water stays below the top of the embankment", f"{top_water}<=Top_elev"),
            ("Step is short enough for the outlets", f"MIN({outflows})>=-0.000001"),
        )
        for row, (label, test) in enumerate(checks, 5):
            put(ws, f"F{row}", label)
            put(ws, f"G{row}", f'=IF({test},"OK","CHECK")', align="center")

        criteria = f"B{CRITERIA_ROW}:D{CRITERIA_ROW + 2}"
        balance = f"B{ROW['closes']}:D{ROW['closes']}"
        inputs = f"G5:G{4 + len(checks)}"
        # Counts what is good, not what is bad: a cell that shows an error is neither.
        good = f'COUNTIF({criteria},"PASS")+COUNTIF({balance},"OK")+COUNTIF({inputs},"OK")'
        everything = f"COUNTA({criteria})+COUNTA({balance})+COUNTA({inputs})"
        put(ws, "B5", f'=IF({good}={everything},"PASS","FAIL")', bold=True, align="right")
        for cells in ("B5:B5", criteria, balance, inputs):
            verdicts(ws, cells)

        flows, routed = self.sheets["Hydrographs"], self.sheets["Routing"]
        time = column(flows, "B", FIRST, LAST)
        for i, (storm, anchor) in enumerate(zip(STORMS, ("A39", "C39", "A57"), strict=True)):
            line_chart(ws, anchor, f"{storm} storm", "Time (h)", "Flow (cfs)", (
                ("Pre-development", time, column(flows, letter(3 + 2 * i), FIRST, LAST), PRE, True),
                ("Post-development, no pond", time, column(flows, letter(4 + 2 * i), FIRST, LAST), POST, False),
                ("Post-development, routed", time, column(routed, letter(8 + 8 * i), FIRST, LAST), ROUTED, False),
            ), x_range=(10, 20, 2))  # fmt: skip
        line_chart(ws, "C57", "Water level in the pond", "Time (h)", "Elevation (ft)", [
            (storm, time, column(routed, letter(9 + 8 * i), FIRST, LAST), STORM_RAMP[i], False)
            for i, storm in enumerate(STORMS)
        ], x_range=(8, 36, 4))  # fmt: skip
        ws.row_breaks.append(Break(id=37))  # charts print on their own page
        ws.freeze_panes = "A4"

    def notes(self) -> None:
        ws = self.sheets["Notes"]
        title(ws, "Notes", "Methods, sources, assumptions and limits.")
        widths(ws, A=30, B=100)
        row = 4
        for heading, items in NOTES:
            band(ws, row, heading, "A", "B")
            row += 1
            for label, text in items:
                put(ws, f"A{row}", label, bold=True).alignment = WRAP
                put(ws, f"B{row}", text).alignment = WRAP
                ws.row_dimensions[row].height = 14 * max(1, -(-len(text) // 95), -(-len(label) // 28))
                row += 1
            row += 1

    def page_setup(self) -> None:
        for ws in self.sheets.values():
            ws.sheet_view.showGridLines = False
            ws.page_setup.orientation = "landscape"
            ws.page_setup.fitToWidth, ws.page_setup.fitToHeight = 1, 0
            ws.sheet_properties.pageSetUpPr.fitToPage = True
            ws.oddFooter.left.text = "Example design, not for construction"
            ws.oddFooter.center.text = "&A"
            ws.oddFooter.right.text = "Page &P of &N"
        self.sheets["Inputs"].sheet_properties.tabColor = "F2A600"
        self.sheets["Summary"].sheet_properties.tabColor = "257DE0"


def write(path: Path, design: Design | None = None) -> dict:
    """Writes the workbook, then stores calculated values in it so that viewers which do not calculate show numbers."""
    Builder(design or Design()).build().save(path)
    return formualizer.recalculate_file(str(path.resolve()))
