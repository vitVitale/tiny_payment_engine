package com.tpe.invariantchecker.job;

import com.tpe.invariantchecker.ProductionChecks;
import com.tpe.invariantchecker.Violation;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs one check and publishes its result (specs/26-observability.md §12): {@code tpe_invariant_violations{check}},
 * the count of the last run that completed, {@code tpe_invariant_last_success_timestamp_seconds{check}}, when that
 * was, and {@code tpe_invariant_check_duration_seconds{check}}, every run's duration. A run that fails (a database
 * down, a standby missing) changes neither gauge: the violations stay those of the last run that completed, and the
 * timestamp ages until {@code InvariantCheckStale} fires. Before its first completed run a check has no violation
 * count ({@code NaN}) and a timestamp of 0, so a check that never runs is stale too.
 */
final class CheckRunner {

    static final String VIOLATIONS = "tpe.invariant.violations";
    static final String LAST_SUCCESS = "tpe.invariant.last.success.timestamp";
    static final String DURATION = "tpe.invariant.check.duration";

    /** At most this many violations of one run are logged; the gauge has the count. */
    static final int LOGGED_VIOLATIONS = 20;

    private static final Logger log = LoggerFactory.getLogger(CheckRunner.class);

    private final ProductionChecks.Check check;
    private final ProductionChecks.Databases databases;
    private final ProductionChecks.Settings settings;
    private final Clock clock;
    private final Timer duration;
    private volatile double violations = Double.NaN;
    private volatile double lastSuccess;

    CheckRunner(ProductionChecks.Check check, ProductionChecks.Databases databases, ProductionChecks.Settings settings,
            Clock clock, MeterRegistry registry) {
        this.check = check;
        this.databases = databases;
        this.settings = settings;
        this.clock = clock;
        Gauge.builder(VIOLATIONS, this, runner -> runner.violations).tag("check", check.name())
                .description("Violations found by the check's last completed run").strongReference(true)
                .register(registry);
        Gauge.builder(LAST_SUCCESS, this, runner -> runner.lastSuccess).tag("check", check.name()).baseUnit("seconds")
                .description("When the check last completed, Unix time").strongReference(true).register(registry);
        this.duration = Timer.builder(DURATION).tag("check", check.name())
                .description("How long a run of the check took, failed runs included").register(registry);
    }

    String name() {
        return check.name();
    }

    Duration interval() {
        return check.interval();
    }

    /** Never throws: a scheduled task that throws is not run again. */
    void run() {
        long start = System.nanoTime();
        try {
            List<Violation> found = check.run(databases, settings);
            violations = found.size();
            lastSuccess = clock.millis() / 1000.0;
            report(found);
        } catch (SQLException | RuntimeException e) {
            log.error("Invariant check {} did not run", check.name(), e);
        } finally {
            duration.record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
        }
    }

    private void report(List<Violation> found) {
        if (found.isEmpty()) {
            log.debug("Invariant check {}: no violation", check.name());
            return;
        }
        log.warn("Invariant check {}: {} violation(s)", check.name(), found.size());
        found.stream().limit(LOGGED_VIOLATIONS).forEach(violation -> log.warn("{} violated by {}: {}",
                violation.invariant(), violation.subject(), violation.detail()));
    }
}
