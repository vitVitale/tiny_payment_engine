package com.tpe.invariantchecker.job;

import static org.assertj.core.api.Assertions.assertThat;

import com.tpe.invariantchecker.ProductionChecks;
import com.tpe.invariantchecker.Violation;
import com.tpe.paymentdomain.MutableClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The metrics of specs/26-observability.md §12, and a run that fails changing neither gauge. */
class CheckRunnerTest {

    private static final Instant NOW = Instant.parse("2026-12-10T09:00:00Z");
    private static final ProductionChecks.Settings SETTINGS = new ProductionChecks.Settings(Duration.ofDays(1),
            Duration.ofHours(1), Duration.ofSeconds(35), Duration.ofSeconds(2), Duration.ofSeconds(3),
            Duration.ofMillis(1_200));

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final Deque<Object> outcomes = new ArrayDeque<>();
    private final MutableClock clock = new MutableClock(NOW);

    private final CheckRunner runner = new CheckRunner(new ProductionChecks.Check("INV-3", Duration.ofMinutes(5),
            (databases, settings) -> {
                Object outcome = outcomes.pop();
                if (outcome instanceof SQLException e) {
                    throw e;
                }
                if (outcome instanceof RuntimeException e) {
                    throw e;
                }
                @SuppressWarnings("unchecked")
                List<Violation> violations = (List<Violation>) outcome;
                return violations;
            }), null, SETTINGS, clock, registry);

    @Test
    void beforeItsFirstRunACheckHasNoCountAndATimestampOfZeroSoItIsStale() {
        assertThat(violations()).isNaN();
        assertThat(lastSuccess()).isZero();
    }

    @Test
    void aCompletedRunPublishesItsViolationsAndWhen() {
        outcomes.push(List.of(violation(), violation()));

        runner.run();

        assertThat(violations()).isEqualTo(2);
        assertThat(lastSuccess()).isEqualTo(NOW.getEpochSecond());
        assertThat(registry.get(CheckRunner.DURATION).tag("check", "INV-3").timer().count()).isEqualTo(1);
    }

    @Test
    void aRunThatFailsChangesNeitherGaugeButIsTimed() {
        outcomes.add(List.of(violation()));
        outcomes.add(new SQLException("connection refused"));
        outcomes.add(new IllegalStateException("bug"));
        runner.run();
        clock.advance(Duration.ofMinutes(5));

        runner.run();
        runner.run();

        assertThat(violations()).isEqualTo(1);
        assertThat(lastSuccess()).isEqualTo(NOW.getEpochSecond());
        assertThat(registry.get(CheckRunner.DURATION).tag("check", "INV-3").timer().count()).isEqualTo(3);
    }

    @Test
    void aCleanRunAfterViolationsResetsTheCount() {
        outcomes.add(List.of(violation()));
        outcomes.add(List.of());
        runner.run();
        clock.advance(Duration.ofMinutes(5));

        runner.run();

        assertThat(violations()).isZero();
        assertThat(lastSuccess()).isEqualTo(NOW.plus(Duration.ofMinutes(5)).getEpochSecond());
    }

    private double violations() {
        return registry.get(CheckRunner.VIOLATIONS).tag("check", "INV-3").gauge().value();
    }

    private double lastSuccess() {
        return registry.get(CheckRunner.LAST_SUCCESS).tag("check", "INV-3").gauge().value();
    }

    private static Violation violation() {
        return new Violation("INV-3", "payment", "REJECTED with an ACTIVE hold");
    }
}
