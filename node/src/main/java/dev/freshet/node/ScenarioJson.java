package dev.freshet.node;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.freshet.engine.Scenario;
import dev.freshet.hydro.Storm;
import java.util.Set;

/** Scenarios as JSON. Every field has a default; unknown fields are refused, because they are usually typing mistakes. */
final class ScenarioJson {
    private static final Set<String> FIELDS =
            Set.of("id", "seed", "reaches", "gaugeEvery", "steps", "dtSeconds", "partitions", "checkpointEvery", "storm");
    /** Beyond this, a program that keeps numbers as doubles, as every browser does, takes two different seeds for the same. */
    private static final long MAX_SEED = (1L << 53) - 1;
    private static final Set<String> STORM_FIELDS = Set.of("depthMm", "centreX", "centreY", "radiusKm", "speedKmh", "headingDeg");

    private ScenarioJson() {}

    static Scenario read(JsonNode n) {
        known(n, FIELDS);
        JsonNode s = n.path("storm");
        known(s, STORM_FIELDS);
        Storm storm = new Storm(number(s, "depthMm", 110), number(s, "centreX", 0), number(s, "centreY", 0),
                number(s, "radiusKm", 40), number(s, "speedKmh", 20), number(s, "headingDeg", 45));
        long seed = integer(n, "seed", 7);
        if (seed < -MAX_SEED || seed > MAX_SEED) {
            throw new IllegalArgumentException("seed must be between " + -MAX_SEED + " and " + MAX_SEED);
        }
        return new Scenario(seed, (int) integer(n, "reaches", 2000), (int) integer(n, "gaugeEvery", 1),
                (int) integer(n, "steps", 480), number(n, "dtSeconds", 900), storm, (int) integer(n, "partitions", 12),
                (int) integer(n, "checkpointEvery", 24));
    }

    private static void known(JsonNode n, Set<String> fields) {
        if (!n.isMissingNode() && !n.isObject()) {
            throw new IllegalArgumentException("expected a JSON object");
        }
        n.fieldNames().forEachRemaining(f -> {
            if (!fields.contains(f)) {
                throw new IllegalArgumentException("unknown field \"" + f + "\"");
            }
        });
    }

    private static double number(JsonNode n, String field, double otherwise) {
        JsonNode v = n.path(field);
        if (v.isMissingNode()) {
            return otherwise;
        }
        if (!v.isNumber()) {
            throw new IllegalArgumentException(field + " must be a number");
        }
        return v.doubleValue();
    }

    private static long integer(JsonNode n, String field, long otherwise) {
        JsonNode v = n.path(field);
        if (v.isMissingNode()) {
            return otherwise;
        }
        if (!v.isIntegralNumber() || !(field.equals("seed") ? v.canConvertToLong() : v.canConvertToInt())) {
            throw new IllegalArgumentException(field + " must be a whole number in range");
        }
        return v.longValue();
    }

    static ObjectNode write(ObjectMapper json, Scenario s) {
        ObjectNode n = json.createObjectNode();
        n.put("seed", s.seed()).put("reaches", s.reaches()).put("gaugeEvery", s.gaugeEvery()).put("steps", s.steps());
        n.put("dtSeconds", s.dtSeconds()).put("partitions", s.partitions()).put("checkpointEvery", s.checkpointEvery());
        Storm t = s.storm();
        n.putObject("storm").put("depthMm", t.depthMm()).put("centreX", t.centreX()).put("centreY", t.centreY())
                .put("radiusKm", t.radiusKm()).put("speedKmh", t.speedKmh()).put("headingDeg", t.headingDeg());
        return n;
    }

    static String fingerprint(long value) {
        return String.format("%016x", value);
    }
}
