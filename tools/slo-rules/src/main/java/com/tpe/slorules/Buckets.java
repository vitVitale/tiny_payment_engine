package com.tpe.slorules;

import com.tpe.observability.config.SloBoundaries;
import java.time.Duration;
import java.util.List;
import java.util.Locale;

/**
 * The histogram buckets a latency SLI may name: the boundaries every service configures from {@link SloBoundaries}
 * (25 §11), which the telemetry contract test checks in each service's scrape output.
 */
final class Buckets {

    private Buckets() {}

    /** Rejects a threshold that is not a configured boundary of the histogram; Prometheus would see no such bucket. */
    static void check(String sloId, Selector histogram, double threshold) {
        String metric = histogram.metric();
        if (!metric.endsWith("_seconds")) {
            throw new SloFileException(sloId + ": a latency histogram must be a *_seconds timer, not " + metric);
        }
        String meter = metric.substring(0, metric.length() - "_seconds".length()).replace('_', '.');
        List<Duration> boundaries = SloBoundaries.DEFAULTS.get(meter);
        if (boundaries == null) {
            throw new SloFileException(sloId + ": " + meter + " has no SLO boundaries in SloBoundaries");
        }
        boolean exists = boundaries.stream().anyMatch(boundary -> boundary.toNanos() / 1e9 == threshold);
        if (!exists) {
            throw new SloFileException(String.format(Locale.ROOT,
                    "%s: threshold %s s is not a bucket of %s; its buckets are %s",
                    sloId, threshold, meter, boundaries));
        }
    }

    /** The {@code le} label value Micrometer's Prometheus registry writes for a boundary: {@code 1.0}, {@code 0.05}. */
    static String le(double threshold) {
        return Double.toString(threshold);
    }
}
