package com.tpe.consumerlagexporter;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.OptionalDouble;
import org.junit.jupiter.api.Test;

/** Only the active instance has lag series (26 §10): losing the election clears them, a late read publishes none. */
class LagMetricsTest {

    private static final List<PartitionLag> LAGS = List.of(
            new PartitionLag("payments.events", "notification-service", 0, 4, OptionalDouble.of(12.5)),
            new PartitionLag("csm.inbound.events", "payment-orchestrator", 2, 1, OptionalDouble.empty()));

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final LagMetrics metrics = new LagMetrics(registry);

    @Test
    void theActiveInstancePublishesSecondsWhereKnownAndRecordsEverywhere() {
        metrics.elected(true);

        metrics.publishIfActive(LAGS);

        assertThat(registry.get(LagMetrics.SECONDS).tags("topic", "payments.events", "group", "notification-service",
                "partition", "0").gauge().value()).isEqualTo(12.5);
        assertThat(registry.find(LagMetrics.SECONDS).gauges()).hasSize(1);
        assertThat(registry.find(LagMetrics.RECORDS).gauges()).hasSize(2);
    }

    @Test
    void losingTheElectionClearsTheSeries() {
        metrics.elected(true);
        metrics.publishIfActive(LAGS);

        metrics.elected(false);

        assertThat(lagSeries()).isEmpty();
    }

    @Test
    void aFailedReadClearsTheSeriesButKeepsTheInstanceActive() {
        metrics.elected(true);
        metrics.publishIfActive(LAGS);

        metrics.forget();

        assertThat(lagSeries()).isEmpty();
        assertThat(metrics.active()).isTrue();
    }

    @Test
    void aReadThatFinishesAfterTheLossPublishesNothing() {
        metrics.elected(false);

        metrics.publishIfActive(LAGS);

        assertThat(lagSeries()).isEmpty();
    }

    private List<Meter> lagSeries() {
        return registry.getMeters().stream().filter(meter -> meter.getId().getName().startsWith("tpe.consumer.lag"))
                .toList();
    }
}
