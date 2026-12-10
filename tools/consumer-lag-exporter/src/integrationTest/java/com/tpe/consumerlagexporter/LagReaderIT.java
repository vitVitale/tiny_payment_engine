package com.tpe.consumerlagexporter;

import static org.assertj.core.api.Assertions.assertThat;

import com.tpe.paymentdomain.MutableClock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.OptionalDouble;
import java.util.UUID;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The lag of specs/25-service-levels.md §11 against a real broker: now minus the timestamp of the record at the
 * committed offset, growing with wall time while the group is stalled, 0 once it catches up, and never an offset
 * difference turned into time. Observing never moves a group's offsets.
 */
class LagReaderIT {

    private static final Instant T0 = Instant.parse("2026-12-10T09:00:00Z");

    private final String topic = "orders-" + UUID.randomUUID();
    private final TopicPartition p0 = new TopicPartition(topic, 0);
    private final MutableClock clock = new MutableClock(T0.plusSeconds(40));
    private Admin admin;
    private KafkaConsumer<byte[], byte[]> reader;
    private LagReader lagReader;

    @BeforeEach
    void setUp() throws Exception {
        Broker.createTopic(topic, 2);
        Broker.produce(topic, 0, T0, T0.plusSeconds(1), T0.plusSeconds(2));
        admin = Broker.admin();
        reader = Broker.reader();
        lagReader = new LagReader(admin, reader, "consumer-lag-exporter", Duration.ofSeconds(5), clock);
    }

    @AfterEach
    void tearDown() {
        reader.close();
        admin.close();
    }

    @Test
    void aStalledGroupsLagGrowsWithWallTimeAndReturnsToZeroOnceCaughtUp() throws Exception {
        String group = "stalled-" + UUID.randomUUID();
        Broker.commit(group, p0, 1);

        assertThat(lag(group)).isEqualTo(new PartitionLag(topic, group, 0, 2, OptionalDouble.of(39)));

        clock.advance(Duration.ofSeconds(30));
        assertThat(lag(group).seconds()).hasValue(69);

        Broker.commit(group, p0, 3);
        assertThat(lag(group)).isEqualTo(new PartitionLag(topic, group, 0, 0, OptionalDouble.of(0)));
    }

    @Test
    void theAgeIsThatOfTheRecordAtTheOffsetNotOfTheLatestOrAnInterpolation() throws Exception {
        String behind = "behind-" + UUID.randomUUID();
        String oneBehind = "one-behind-" + UUID.randomUUID();
        Broker.commit(behind, p0, 0);
        Broker.commit(oneBehind, p0, 2);

        List<PartitionLag> lags = mine(lagReader.read());

        assertThat(lags).contains(new PartitionLag(topic, behind, 0, 3, OptionalDouble.of(40)),
                new PartitionLag(topic, oneBehind, 0, 1, OptionalDouble.of(38)));
    }

    @Test
    void readingTheLagNeverCommitsForTheObservedGroup() throws Exception {
        String group = "observed-" + UUID.randomUUID();
        Broker.commit(group, p0, 1);
        var before = Broker.committed(group);

        lagReader.read();
        lagReader.read();

        assertThat(Broker.committed(group)).isEqualTo(before);
    }

    @Test
    void theExportersOwnGroupIsNotObserved() throws Exception {
        Broker.commit("consumer-lag-exporter", p0, 0);

        assertThat(lagReader.read()).extracting(PartitionLag::group).doesNotContain("consumer-lag-exporter");
    }

    private PartitionLag lag(String group) throws Exception {
        return mine(lagReader.read()).stream().filter(lag -> lag.group().equals(group)).findFirst().orElseThrow();
    }

    private List<PartitionLag> mine(List<PartitionLag> lags) {
        return lags.stream().filter(lag -> lag.topic().equals(topic)).toList();
    }
}
