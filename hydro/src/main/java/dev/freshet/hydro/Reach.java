package dev.freshet.hydro;

/**
 * One stretch of river plus the land that drains straight into it.
 *
 * @param downstream id of the reach this one flows into, or {@link #OUTLET}
 * @param areaKm2 land draining directly to this reach, excluding everything upstream
 * @param curveNumber NRCS curve number, 0 to 100: how much rain runs off instead of soaking in
 * @param lagHours time from the middle of a burst of runoff to the peak it causes in the channel
 * @param slope channel bed slope, metres per metre
 * @param manningN Manning roughness coefficient
 * @param x easting of the reach's midpoint, km
 * @param y northing of the reach's midpoint, km
 * @param gauge whether the full hydrograph is stored, rather than only its summary
 */
public record Reach(
        int id,
        int downstream,
        double areaKm2,
        double curveNumber,
        double lagHours,
        double lengthM,
        double slope,
        double manningN,
        double widthM,
        double x,
        double y,
        boolean gauge) {
    public static final int OUTLET = -1;

    public Reach {
        require(id >= 0, "id", id);
        require(downstream >= OUTLET && downstream != id, "downstream", downstream);
        require(areaKm2 >= 0 && Double.isFinite(areaKm2), "areaKm2", areaKm2);
        require(curveNumber > 0 && curveNumber <= 100, "curveNumber", curveNumber);
        require(lagHours > 0 && Double.isFinite(lagHours), "lagHours", lagHours);
        require(lengthM > 0 && Double.isFinite(lengthM), "lengthM", lengthM);
        require(slope > 0 && slope < 1, "slope", slope);
        require(manningN > 0 && manningN < 1, "manningN", manningN);
        require(widthM > 0 && Double.isFinite(widthM), "widthM", widthM);
        require(Double.isFinite(x) && Double.isFinite(y), "position", x + "," + y);
    }

    private static void require(boolean ok, String field, Object value) {
        if (!ok) {
            throw new IllegalArgumentException("bad " + field + ": " + value);
        }
    }
}
