"""Text of the Notes sheet: (heading, ((label, text), ...))."""

NOTES = (
    (
        "Status",
        (
            (
                "Purpose",
                "A teaching and portfolio example. It is not sealed engineering and must not be used for construction.",
            ),
            ("Site", "The site, its land cover and its pond are invented. They do not describe a real project."),
            (
                "Rainfall depths",
                "The 2-, 10- and 100-year depths are illustrative round numbers. For a real site take them from NOAA Atlas 14.",
            ),
        ),
    ),
    (
        "Methods",
        (
            (
                "Rainfall pattern",
                "NRCS Type II, 24 hours, interpolated linearly between the 23 points of the printed table [3].",
            ),
            (
                "Runoff depth",
                "Q = (P - Ia)^2 / (P - Ia + S), S = 1000/CN - 10, Ia = 0.2 S, in inches. [1] equations 2-1 to 2-4. Applied to "
                "cumulative rain; the runoff of a step is the difference between two totals.",
            ),
            ("Composite CN", "Weighted by area and not rounded. TR-55 rounds to a whole number."),
            (
                "Unit hydrograph",
                "SCS triangle with Tp = D/2 + 0.6 Tc and Tb = 2.67 Tp [2]. Each ordinate is the mean flow over one step, from the "
                "exact area under the triangle, so that no volume is lost. The peak rate factor works out at 483.4, usually "
                "quoted as 484.",
            ),
            (
                "Convolution",
                "Q(n) = sum of runoff(m) x UH(n - m + 1). The step mean is placed at the end of its step, which shifts every "
                "hydrograph by half a step.",
            ),
            (
                "Storage",
                "V = L W h + (L + W) z h^2 + 4/3 z^2 h^3: the exact volume over a rectangular bottom with side slopes of z to 1 "
                "and square corners.",
            ),
            (
                "Orifices",
                "Q = Cd A (2 g h)^0.5, h measured to the centre of the opening, once the opening is submerged. Below its crown "
                "the opening acts as a weir: the flow follows head^1.5, scaled to meet the orifice equation at the crown.",
            ),
            ("Weirs", "Q = Cw L H^1.5, without end contractions or submergence."),
            (
                "Routing",
                "Modified Puls (storage indication, level pool): 2S2/dt + O2 = I1 + I2 + 2S1/dt - O1 [3], section 8.2. Outflow "
                "and stage are interpolated linearly in the Pond table.",
            ),
            (
                "Criteria",
                "In every storm the routed peak is no more than the pre-development peak, the required freeboard is kept and the "
                "emergency spillway stays dry. Local ordinances differ and often ask for more.",
            ),
        ),
    ),
    (
        "Limits",
        (
            (
                "Outlet pipe",
                "The riser is assumed to control. Check separately that the barrel and any tailwater do not.",
            ),
            (
                "Rainfall peak",
                "The printed rainfall table has no points between 11.75 and 12 hours, so the most intense minutes are averaged. "
                "For 20 acres, CN 80 and 5 inches of rain, peaks stay within 9% of TR-55's graphical method for Tc from 0.1 to "
                "2.4 hours. The Checks sheet makes the comparison for the current inputs.",
            ),
            (
                "Not included",
                "Travel-time calculation for Tc, off-site flow, infiltration, water quality volume, channel protection, "
                "sediment, clogging, embankment and spillway stability, and downstream effects.",
            ),
            ("One catchment", "The pre- and post-development areas are equal and all runoff reaches the pond."),
            (
                "Overtopping",
                "Above the top of the embankment the Pond table is extended in a straight line. The Summary marks such a design "
                "as failed; its flows then have no meaning.",
            ),
            (
                "Large outlets",
                "If an outlet can empty the pond within one step, the routing swings below zero. The Summary then marks the step "
                "as too long.",
            ),
            (
                "Length of run",
                "720 steps. With the default step of 0.05 h that is 36 hours. The water still in the pond at the end is part of "
                "the balance on the Summary.",
            ),
        ),
    ),
    (
        "Sources",
        (
            (
                "[1] TR-55",
                "USDA Soil Conservation Service, Urban Hydrology for Small Watersheds, Technical Release 55, 2nd ed., 1986.",
            ),
            ("[2] NEH 630", "USDA NRCS, National Engineering Handbook, Part 630 Hydrology, chapter 16, Hydrographs."),
            (
                "[3] Chow et al.",
                "Chow, Maidment and Mays, Applied Hydrology, McGraw-Hill, 1988. Section 8.2 and table 14.4.1.",
            ),
        ),
    ),
)
