package com.tpe.slorules;

import java.math.BigDecimal;
import java.util.List;

/** One {@code deploy/slo/<service>.yml} (specs/26-observability.md §8.2). */
record SloFile(String service, int tier, String team, List<Slo> slos) {

    record Slo(String id, String description, BigDecimal objective, Sli sli) {

        /** The error budget: the share of events (or minutes) allowed to be bad. */
        BigDecimal budget() {
            return BigDecimal.ONE.subtract(objective);
        }
    }

    /** The three SLI shapes of §8.2. */
    sealed interface Sli {

        /** A counter of all events and a matcher that selects the bad ones. */
        record Events(Selector selector, String bad) implements Sli {}

        /** A histogram, bad = slower than {@code threshold} seconds, which must be one of its buckets. */
        record Latency(Selector histogram, double threshold) implements Sli {}

        /** One event per minute, bad when {@code badWhen} returns any sample. */
        record Timeslice(String badWhen) implements Sli {}
    }
}
