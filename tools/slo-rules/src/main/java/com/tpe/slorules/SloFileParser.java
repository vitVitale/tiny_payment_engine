package com.tpe.slorules;

import com.tpe.slorules.SloFile.Sli;
import com.tpe.slorules.SloFile.Slo;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/** Reads an SLO file strictly: an unknown or missing field is an error, never a default. */
final class SloFileParser {

    private SloFileParser() {}

    static SloFile parse(String text) {
        Object root = new Yaml(new SafeConstructor(new LoaderOptions())).load(text);
        Map<String, Object> file = mapping(root, "the SLO file", Set.of("service", "tier", "team", "slos"));
        String service = string(file, "service", "the SLO file");
        int tier = integer(file, "tier", "the SLO file");
        if (tier < 0 || tier > 2) {
            throw new SloFileException("tier must be 0, 1 or 2 (25 §2), not " + tier);
        }
        String team = string(file, "team", "the SLO file");
        List<Slo> slos = new ArrayList<>();
        Set<String> ids = new TreeSet<>();
        for (Object entry : list(file, "slos", "the SLO file")) {
            Slo slo = slo(entry);
            if (!ids.add(slo.id())) {
                throw new SloFileException(slo.id() + " is declared twice");
            }
            slos.add(slo);
        }
        if (slos.isEmpty()) {
            throw new SloFileException("slos must not be empty");
        }
        return new SloFile(service, tier, team, List.copyOf(slos));
    }

    private static Slo slo(Object entry) {
        Map<String, Object> slo = mapping(entry, "an SLO", Set.of("id", "description", "objective", "sli"));
        String id = string(slo, "id", "an SLO");
        String description = string(slo, "description", id);
        BigDecimal objective = number(slo, "objective", id);
        if (objective.signum() <= 0 || objective.compareTo(BigDecimal.ONE) >= 0) {
            throw new SloFileException(id + ": objective must be between 0 and 1 exclusive, not " + objective);
        }
        return new Slo(id, description, objective, sli(slo.get("sli"), id));
    }

    private static Sli sli(Object value, String id) {
        String where = id + ".sli";
        Map<String, Object> sli = mapping(value, where, Set.of("events", "latency", "timeslice"));
        if (sli.size() != 1) {
            throw new SloFileException(where + " must have exactly one of events, latency, timeslice");
        }
        Map.Entry<String, Object> shape = sli.entrySet().iterator().next();
        String shapeWhere = where + "." + shape.getKey();
        return switch (shape.getKey()) {
            case "events" -> {
                Map<String, Object> events = mapping(shape.getValue(), shapeWhere, Set.of("selector", "bad"));
                yield new Sli.Events(
                        Selector.parse(string(events, "selector", shapeWhere), shapeWhere + ": selector"),
                        string(events, "bad", shapeWhere));
            }
            case "latency" -> {
                Map<String, Object> latency =
                        mapping(shape.getValue(), shapeWhere, Set.of("histogram", "threshold"));
                Selector histogram =
                        Selector.parse(string(latency, "histogram", shapeWhere), shapeWhere + ": histogram");
                double threshold = number(latency, "threshold", shapeWhere).doubleValue();
                Buckets.check(id, histogram, threshold);
                yield new Sli.Latency(histogram, threshold);
            }
            case "timeslice" -> {
                Map<String, Object> timeslice = mapping(shape.getValue(), shapeWhere, Set.of("bad_when"));
                yield new Sli.Timeslice(string(timeslice, "bad_when", shapeWhere));
            }
            default -> throw new IllegalStateException(shape.getKey());
        };
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapping(Object value, String where, Set<String> fields) {
        if (!(value instanceof Map<?, ?> map)) {
            throw new SloFileException(where + " must be a mapping");
        }
        Set<String> unknown = new TreeSet<>();
        for (Object key : map.keySet()) {
            if (!fields.contains(String.valueOf(key))) {
                unknown.add(String.valueOf(key));
            }
        }
        if (!unknown.isEmpty()) {
            throw new SloFileException(where + " has unknown fields " + unknown + "; allowed: " + new TreeSet<>(fields));
        }
        return (Map<String, Object>) map;
    }

    private static Object required(Map<String, Object> object, String field, String where) {
        Object value = object.get(field);
        if (value == null) {
            throw new SloFileException(where + " is missing " + field);
        }
        return value;
    }

    private static String string(Map<String, Object> object, String field, String where) {
        Object value = required(object, field, where);
        if (!(value instanceof String text) || text.isBlank()) {
            throw new SloFileException(where + ": " + field + " must be a non-empty string");
        }
        return text.strip();
    }

    private static int integer(Map<String, Object> object, String field, String where) {
        if (!(required(object, field, where) instanceof Integer value)) {
            throw new SloFileException(where + ": " + field + " must be an integer");
        }
        return value;
    }

    private static BigDecimal number(Map<String, Object> object, String field, String where) {
        return switch (required(object, field, where)) {
            case Integer value -> BigDecimal.valueOf(value);
            case Double value -> BigDecimal.valueOf(value);
            default -> throw new SloFileException(where + ": " + field + " must be a number");
        };
    }

    private static List<?> list(Map<String, Object> object, String field, String where) {
        if (!(required(object, field, where) instanceof List<?> value)) {
            throw new SloFileException(where + ": " + field + " must be a list");
        }
        return value;
    }
}
