"""Published tables, copied as printed."""

# NRCS Type II 24-hour rainfall: (hour, fraction of the total fallen). Chow, Maidment and Mays (1988), table 14.4.1.
# The Java module uses the same table (hydro/.../Storm.java); a test keeps the two equal.
TYPE_II = (
    (0, 0), (2, 0.022), (4, 0.048), (6, 0.080), (7, 0.098), (8, 0.120), (8.5, 0.133), (9, 0.147), (9.5, 0.163),
    (9.75, 0.172), (10, 0.181), (10.5, 0.204), (11, 0.235), (11.5, 0.283), (11.75, 0.357), (12, 0.663),
    (12.5, 0.735), (13, 0.772), (13.5, 0.799), (14, 0.820), (16, 0.880), (20, 0.952), (24, 1),
)  # fmt: skip

SOIL_GROUPS = ("A", "B", "C", "D")

# Curve numbers for hydrologic soil groups A to D, average runoff condition. TR-55 (1986), tables 2-2a to 2-2c.
CURVE_NUMBERS = {
    "Open space, good (grass > 75%)": (39, 61, 74, 80),
    "Open space, fair (grass 50-75%)": (49, 69, 79, 84),
    "Open space, poor (grass < 50%)": (68, 79, 86, 89),
    "Impervious (roofs, drives, parking)": (98, 98, 98, 98),
    "Streets, paved, curb and storm sewer": (98, 98, 98, 98),
    "Streets, gravel, with right-of-way": (76, 85, 89, 91),
    "Commercial and business (85% imp.)": (89, 92, 94, 95),
    "Industrial (72% imp.)": (81, 88, 91, 93),
    "Residential, 1/8 ac lots (65% imp.)": (77, 85, 90, 92),
    "Residential, 1/4 ac lots (38% imp.)": (61, 75, 83, 87),
    "Residential, 1/3 ac lots (30% imp.)": (57, 72, 81, 86),
    "Residential, 1/2 ac lots (25% imp.)": (54, 70, 80, 85),
    "Residential, 1 ac lots (20% imp.)": (51, 68, 79, 84),
    "Residential, 2 ac lots (12% imp.)": (46, 65, 77, 82),
    "Newly graded, no vegetation": (77, 86, 91, 94),
    "Row crops, straight row, good": (67, 78, 85, 89),
    "Pasture, good": (39, 61, 74, 80),
    "Pasture, fair": (49, 69, 79, 84),
    "Pasture, poor": (68, 79, 86, 89),
    "Meadow, mown for hay": (30, 58, 71, 78),
    "Brush, good": (30, 48, 65, 73),
    "Woods, good": (30, 55, 70, 77),
    "Woods, fair": (36, 60, 73, 79),
    "Woods, poor": (45, 66, 77, 83),
}

# Unit peak discharge coefficients (Ia/P, C0, C1, C2), Type II. TR-55 (1986), table F-1.
UNIT_PEAK_TYPE_II = (
    (0.10, 2.55323, -0.61512, -0.16403),
    (0.30, 2.46532, -0.62257, -0.11657),
    (0.35, 2.41896, -0.61594, -0.08820),
    (0.40, 2.36409, -0.59857, -0.05621),
    (0.45, 2.29238, -0.57005, -0.02281),
    (0.50, 2.20282, -0.51599, -0.01259),
)

# Detention storage coefficients C0 to C3, Types II and III. TR-55 (1986), table F-2.
STORAGE_TYPE_II = (0.682, -1.43, 1.64, -0.804)
