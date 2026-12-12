package com.tpe.slorules;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A series selector of an SLO file, {@code metric{matchers}}, checked when the file is read. */
record Selector(String metric, String matchers) {

    private static final Pattern FORM = Pattern.compile("([a-zA-Z_:][a-zA-Z0-9_:]*)\\{(.*)}");

    static Selector parse(String text, String where) {
        Matcher parts = FORM.matcher(text);
        if (!parts.matches()) {
            throw new SloFileException(where + " must be metric{matchers}, not " + text);
        }
        return new Selector(parts.group(1), parts.group(2));
    }

    /** This selector with a suffix to the metric name and an extra matcher: {@code metric_count{a="1",b="2"}}. */
    String with(String suffix, String matcher) {
        String all = matcher == null ? matchers : matchers.isBlank() ? matcher : matchers + "," + matcher;
        return metric + suffix + "{" + all + "}";
    }

    @Override
    public String toString() {
        return with("", null);
    }
}
