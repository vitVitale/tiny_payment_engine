package com.tpe.consumerlagexporter;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import java.util.List;

/**
 * {@code tpe_consumer_lag_seconds} and {@code tpe_consumer_lag_records} by {@code topic}, {@code group} and
 * {@code partition} (26 §10). Only the active instance has series: losing the election clears them, and a read that
 * finishes after the loss publishes nothing, so two instances never both report a partition. A failed read clears
 * them too ({@link #forget}).
 */
final class LagMetrics {

    static final String SECONDS = "tpe.consumer.lag.seconds";
    static final String RECORDS = "tpe.consumer.lag.records";

    private final MultiGauge seconds;
    private final MultiGauge records;
    private boolean active;

    LagMetrics(MeterRegistry registry) {
        this.seconds = MultiGauge.builder(SECONDS).baseUnit("seconds")
                .description("Now minus the timestamp of the record at the group's committed offset; 0 when caught up")
                .register(registry);
        this.records = MultiGauge.builder(RECORDS)
                .description("Records after the group's committed offset").register(registry);
    }

    synchronized boolean active() {
        return active;
    }

    /** Won or lost the election; losing it clears the series. */
    synchronized void elected(boolean active) {
        this.active = active;
        if (!active) {
            publish(List.of());
        }
    }

    /**
     * A read failed: no series rather than the last read's, which would stand still while the real lag grows, and
     * would stay beside the other instance's if this one was cut off from the group.
     */
    synchronized void forget() {
        publish(List.of());
    }

    /** The lags of a read, unless the election was lost meanwhile. */
    synchronized void publishIfActive(List<PartitionLag> lags) {
        if (active) {
            publish(lags);
        }
    }

    private void publish(List<PartitionLag> lags) {
        seconds.register(lags.stream().filter(lag -> lag.seconds().isPresent())
                .map(lag -> MultiGauge.Row.of(tags(lag), lag.seconds().getAsDouble())).toList(), true);
        records.register(lags.stream().map(lag -> MultiGauge.Row.of(tags(lag), lag.records())).toList(), true);
    }

    private static Tags tags(PartitionLag lag) {
        return Tags.of("topic", lag.topic(), "group", lag.group(), "partition", Integer.toString(lag.partition()));
    }
}
