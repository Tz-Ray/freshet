# Detention basin workbook

Generates an Excel workbook that sizes a stormwater detention basin: rainfall to runoff to hydrograph to pond, for the
2-, 10- and 100-year storms, before and after development. Python only lays the workbook out. Every result is an Excel
formula, so changing a yellow cell on the Inputs sheet changes everything that depends on it.

It uses the same rainfall table, runoff equation and unit hydrograph as the Java `hydro` module, in US customary units.

**This is a portfolio example, not sealed engineering.** The site is invented and the rainfall depths are illustrative.

## Run

Needs [uv](https://docs.astral.sh/uv/).

```
cd civil
uv run freshet-pond --out pond.xlsx
uv run pytest
```

## Sheets

| Sheet | Content |
|---|---|
| Summary | Peaks, water levels, storage, freeboard, pass or fail for each storm, water balance, charts |
| Inputs | Site, land cover, timing, rainfall, pond and outlets. The only sheet to edit |
| Tables | Published curve numbers, Type II rainfall and TR-55 coefficients |
| Rainfall, Unit hydrograph, Runoff, Hydrographs | Curve-number runoff and SCS triangular unit hydrograph, step by step |
| Pond | Stage, storage and discharge of a four-stage outlet, and the storage indication curve |
| Routing | Modified Puls routing |
| Checks | The same peaks and storage by TR-55's hand methods |
| Notes | Equations, sources, assumptions and limits |

## How it was checked

`reference.py` does the whole calculation again in plain Python, without Excel. That reference is tested against:

- TR-55 table 2-1 (65 of its runoff depths) and worked examples 2-1, 4-1 and 6-1;
- the level-pool routing example in Chow, Maidment and Mays, *Applied Hydrology*, section 8.2. Its numbers were taken
  from university lecture slides that work the example, not from the book itself;
- the closed-form answer for a linear reservoir, conservation of volume, and direct integration of the pond's water
  balance without a routing table.

The workbook is then recalculated by real spreadsheet engines and compared with the reference in about 13,000 cells, for
eight designs that include an overtopped pond and unsound inputs. Another test changes each single-cell input in turn.
Two engines come with the development dependencies. LibreOffice joins in when `soffice` is on the path and is skipped
otherwise. Further tests check that no result is typed in as a number and that no cell shows an error.

Not checked: Microsoft Excel itself has not been run on the workbook.

## Limits

- Level pool, free outfall, no outlet pipe or tailwater. The Notes sheet has the full list.
- Time of concentration is an input. It is not calculated.
- A land cover row with an area gives `#N/A` until it has a cover and a soil group, or a curve number of its own. The
  verdict is FAIL until then.
