"""The inputs of a design. Elevations and lengths in feet, areas in acres, rain in inches, time in hours."""

from dataclasses import dataclass

STORMS = ("2-year", "10-year", "100-year")
COVER_ROWS = 6
STEPS = 720  # rows in every time series after time zero
UH_ROWS = 80  # longest unit hydrograph the workbook can hold, in steps
STAGES = 60  # rows in the pond table above the bottom


@dataclass(frozen=True)
class Cover:
    description: str
    soil_group: str
    acres: float
    cn_override: float | None = None


@dataclass(frozen=True)
class Design:
    """The defaults describe an invented 20-acre residential site."""

    site_acres: float = 20.0
    pre_cover: tuple[Cover, ...] = (Cover("Pasture, good", "C", 14.0), Cover("Woods, good", "C", 6.0))
    post_cover: tuple[Cover, ...] = (
        Cover("Residential, 1/4 ac lots (38% imp.)", "C", 14.0),
        Cover("Open space, good (grass > 75%)", "C", 3.0),
        Cover("Woods, good", "C", 1.5),
        Cover("Impervious (roofs, drives, parking)", "C", 1.5),
    )
    tc_pre_h: float = 0.60
    tc_post_h: float = 0.30
    rain_2_in: float = 3.2
    rain_10_in: float = 5.0
    rain_100_in: float = 8.0

    bottom_elev: float = 100.0
    top_elev: float = 106.0
    bottom_length: float = 220.0
    bottom_width: float = 120.0
    side_slope: float = 3.0  # horizontal to one vertical

    low_invert: float = 100.0
    low_diameter_in: float = 18.0
    low_cd: float = 0.60
    upper_invert: float = 101.2
    upper_width: float = 3.0
    upper_height: float = 1.25
    upper_cd: float = 0.60
    riser_crest: float = 104.0
    riser_length: float = 12.0
    riser_cw: float = 3.33
    spillway_crest: float = 105.0
    spillway_length: float = 20.0
    spillway_cw: float = 2.6

    freeboard_ft: float = 1.0
    ia_ratio: float = 0.2
    step_h: float = 0.05

    @property
    def rain_in(self) -> tuple[float, float, float]:
        return self.rain_2_in, self.rain_10_in, self.rain_100_in
