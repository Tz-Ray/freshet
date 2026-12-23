"""Three spreadsheet engines with one interface: open a workbook once, enter a design, recalculate, read any cell."""

import shutil
import subprocess
from pathlib import Path

import formualizer
import ironcalc
import openpyxl
from openpyxl.utils.cell import coordinate_to_tuple as position

from freshet_pond.design import Design
from freshet_pond.layout import input_cells

SOFFICE = shutil.which("soffice") or shutil.which("libreoffice")


def changes(before: Design, after: Design) -> dict[str, object]:
    """The input cells a user would retype to turn one design into the other."""
    old, new = input_cells(before), input_cells(after)
    return {cell: value for cell, value in new.items() if value != old[cell]}


class Formualizer:
    def __init__(self, path: Path, work: Path) -> None:
        self.book = formualizer.load_workbook(str(path))
        self.design = Design()

    def enter(self, design: Design) -> None:
        for cell, value in changes(self.design, design).items():
            self.book.set_value("Inputs", *position(cell), value)
        self.design = design
        self.book.evaluate_all()

    def read(self, sheet: str, cell: str) -> object:
        return self.book.get_value(sheet, *position(cell))


class IronCalc:
    def __init__(self, path: Path, work: Path) -> None:
        self.model = ironcalc.load_from_xlsx(str(path), "en", "UTC", "en")
        self.sheets = openpyxl.load_workbook(path, read_only=True).sheetnames
        self.design = Design()

    def enter(self, design: Design) -> None:
        for cell, value in changes(self.design, design).items():
            text = "" if value is None else str(value)
            self.model.set_user_input(self.sheets.index("Inputs"), *position(cell), text)
        self.design = design
        self.model.evaluate()

    def read(self, sheet: str, cell: str) -> object:
        return self.model.get_cell_value(self.sheets.index(sheet), *position(cell))


class LibreOffice:
    def __init__(self, path: Path, work: Path) -> None:
        self.book, self.work = openpyxl.load_workbook(path), work
        self.design = Design()

    def enter(self, design: Design) -> None:
        for cell, value in changes(self.design, design).items():
            self.book["Inputs"][cell].value = value
        self.design = design
        source = self.work / "changed.xlsx"
        self.book.save(source)  # drops the stored results, so every number read below was calculated by LibreOffice
        assert openpyxl.load_workbook(source, read_only=True, data_only=True)["Summary"]["B9"].value is None
        subprocess.run(
            [SOFFICE, "--headless", "--norestore", f"-env:UserInstallation={(self.work / 'profile').as_uri()}",
             "--convert-to", "xlsx", "--outdir", str(self.work / "out"), str(source)],
            check=True, capture_output=True, timeout=180,
        )  # fmt: skip
        self.values = openpyxl.load_workbook(self.work / "out" / source.name, data_only=True)

    def read(self, sheet: str, cell: str) -> object:
        return self.values[sheet][cell].value
