package com.tpe.slorules;

/** The generator of specs/26-observability.md §8.2: the text of one SLO file → the text of its Prometheus rules. */
public final class SloRules {

    private SloRules() {}

    /** @throws SloFileException when the SLO file has an unknown field, misses one, or names a bucket that does not exist */
    public static String generate(String sloFile) {
        return RuleWriter.write(SloFileParser.parse(sloFile));
    }
}
