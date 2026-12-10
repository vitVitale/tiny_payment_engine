package com.tpe.consumerlagexporter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Two instances, one active by group membership (26 §10); the other takes over when the active one stops. */
class ElectionIT {

    private final String group = "consumer-lag-exporter-" + UUID.randomUUID();
    private final AtomicBoolean firstActive = new AtomicBoolean();
    private final AtomicBoolean secondActive = new AtomicBoolean();
    private final Election first = election(firstActive);
    private final Election second = election(secondActive);

    @AfterEach
    void stop() {
        first.stop();
        second.stop();
    }

    @Test
    void exactlyOneInstanceIsActiveAndTheOtherTakesOverWhenItStops() throws Exception {
        Broker.createTopic("election-" + UUID.randomUUID(), 3);
        first.start();
        second.start();

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(firstActive.get() ^ secondActive.get()).as("exactly one active").isTrue());
        await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(firstActive.get() ^ secondActive.get()).isTrue());

        Election active = firstActive.get() ? first : second;
        AtomicBoolean standby = firstActive.get() ? secondActive : firstActive;
        active.stop();

        await().atMost(Duration.ofSeconds(30)).untilTrue(standby);
        assertThat(firstActive.get() && secondActive.get()).isFalse();
    }

    private Election election(AtomicBoolean active) {
        var properties = new LagExporterProperties(Broker.bootstrapServers(), group, Duration.ofSeconds(1),
                Duration.ofSeconds(5), Duration.ofSeconds(6), Map.of());
        return new Election(properties, active::set);
    }
}
