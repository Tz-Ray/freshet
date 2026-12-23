"""Where every input lives on the Inputs sheet."""

from dataclasses import dataclass

from freshet_pond.design import COVER_ROWS, STEPS, Cover, Design

PRE_COVER_ROW = 9
POST_COVER_ROW = 21

Value = str | float | None


@dataclass(frozen=True)
class Scalar:
    """A single input cell on the Inputs sheet."""

    cell: str
    name: str
    label: str
    unit: str
    field: str  # of Design
    limits: tuple[str, str]
    note: str = ""


SCALARS = (
    Scalar("C5", "Site_acres", "Drainage area to the pond", "ac", "site_acres", ("0.01", "2000")),
    Scalar("C32", "Tc_pre", "Time of concentration, pre", "h", "tc_pre_h", ("0.1", "2.4"),
           "From a separate TR-55 travel-time calculation"),
    Scalar("C33", "Tc_post", "Time of concentration, post", "h", "tc_post_h", ("0.1", "2.4"),
           "As above, along the storm sewer"),
    Scalar("C37", "Rain_2", "2-year, 24-hour depth", "in", "rain_2_in", ("0.1", "60"),
           "Illustrative. Use NOAA Atlas 14 for a real site"),
    Scalar("C38", "Rain_10", "10-year, 24-hour depth", "in", "rain_10_in", ("0.1", "60"), "Illustrative"),
    Scalar("C39", "Rain_100", "100-year, 24-hour depth", "in", "rain_100_in", ("0.1", "60"), "Illustrative"),
    Scalar("C42", "Bottom_elev", "Pond bottom elevation", "ft", "bottom_elev", ("-1000", "20000"),
           "Assumed local datum"),
    Scalar("C43", "Top_elev", "Top of embankment elevation", "ft", "top_elev",
           ("Bottom_elev+0.5", "Bottom_elev+50")),
    Scalar("C44", "Bottom_length", "Bottom length", "ft", "bottom_length", ("1", "10000")),
    Scalar("C45", "Bottom_width", "Bottom width", "ft", "bottom_width", ("1", "10000")),
    Scalar("C46", "Side_slope", "Side slope, horizontal to 1 vertical", "ft/ft", "side_slope", ("0", "20"),
           "3 or flatter is usual for mown slopes"),
    Scalar("C49", "Low_invert", "Low-flow orifice invert", "ft", "low_invert", ("Bottom_elev", "Top_elev")),
    Scalar("C50", "Low_diameter", "Low-flow orifice diameter", "in", "low_diameter_in", ("0.5", "120")),
    Scalar("C51", "Low_Cd", "Low-flow orifice coefficient", "-", "low_cd", ("0.3", "1"),
           "0.60 for a sharp edge"),
    Scalar("C52", "Upper_invert", "Upper opening invert", "ft", "upper_invert", ("Bottom_elev", "Top_elev"),
           "Rectangular opening in the riser"),
    Scalar("C53", "Upper_width", "Upper opening width", "ft", "upper_width", ("0", "100"),
           "Zero removes it"),
    Scalar("C54", "Upper_height", "Upper opening height", "ft", "upper_height", ("0.05", "20")),
    Scalar("C55", "Upper_Cd", "Upper opening coefficient", "-", "upper_cd", ("0.3", "1")),
    Scalar("C56", "Riser_crest", "Riser rim elevation", "ft", "riser_crest", ("Bottom_elev", "Top_elev")),
    Scalar("C57", "Riser_length", "Riser rim weir length", "ft", "riser_length", ("0", "500"),
           "Three open sides of a 4 ft box"),
    Scalar("C58", "Riser_Cw", "Riser rim weir coefficient", "ft^0.5/s", "riser_cw", ("2", "4"),
           "3.33 for a sharp crest"),
    Scalar("C59", "Spillway_crest", "Emergency spillway crest", "ft", "spillway_crest",
           ("Bottom_elev", "Top_elev")),
    Scalar("C60", "Spillway_length", "Emergency spillway length", "ft", "spillway_length", ("0", "2000")),
    Scalar("C61", "Spillway_Cw", "Emergency spillway coefficient", "ft^0.5/s", "spillway_cw", ("2", "4"),
           "2.6 for a broad grassed crest"),
    Scalar("C64", "Freeboard_min", "Required freeboard", "ft", "freeboard_ft", ("0", "10"),
           "Local rules vary; often 1 ft over the 100-year stage"),
    Scalar("C65", "Ia_ratio", "Initial abstraction ratio Ia/S", "-", "ia_ratio", ("0.01", "0.3"),
           "0.2 in TR-55, and the curve numbers assume it"),
    Scalar("C66", "Step_h", "Calculation step", "h", "step_h", ("0.0334", "0.1"),
           f"{STEPS} steps are calculated"),
)  # fmt: skip


def input_cells(d: Design) -> dict[str, Value]:
    """Every input cell on the Inputs sheet and its value for this design."""
    cells: dict[str, Value] = {s.cell: getattr(d, s.field) for s in SCALARS}
    for first, cover in ((PRE_COVER_ROW, d.pre_cover), (POST_COVER_ROW, d.post_cover)):
        if len(cover) > COVER_ROWS:
            raise ValueError(f"at most {COVER_ROWS} land covers fit in a table")
        for i in range(COVER_ROWS):
            c = cover[i] if i < len(cover) else Cover(None, None, None)
            row = first + i
            cells |= {f"A{row}": c.description, f"B{row}": c.soil_group, f"D{row}": c.cn_override, f"E{row}": c.acres}
    return cells
