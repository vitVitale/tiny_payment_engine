package com.tpe.consumerlagexporter;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.kafka.clients.consumer.ConsumerPartitionAssignor.GroupSubscription;
import org.apache.kafka.clients.consumer.ConsumerPartitionAssignor.Subscription;
import org.apache.kafka.common.Cluster;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;

/** One active instance by group membership (26 §10): every partition to one member, the same one on any leader. */
class SingleActiveAssignorTest {

    private static final Node BROKER = new Node(1, "kafka", 9092);
    private static final Cluster CLUSTER = new Cluster("tpe", List.of(BROKER), List.of(
            partition("payments.events", 0), partition("payments.events", 1), partition("accounts.events", 0)),
            Set.of(), Set.of());

    private final SingleActiveAssignor assignor = new SingleActiveAssignor();

    @Test
    void theFirstMemberGetsEveryPartitionAndTheOtherNone() {
        var assignment = assignor.assign(CLUSTER, subscription("exporter-b", "exporter-a")).groupAssignment();

        assertThat(assignment.get("exporter-a").partitions()).containsExactly(
                new TopicPartition("accounts.events", 0), new TopicPartition("payments.events", 0),
                new TopicPartition("payments.events", 1));
        assertThat(assignment.get("exporter-b").partitions()).isEmpty();
    }

    @Test
    void aLoneMemberIsActive() {
        var assignment = assignor.assign(CLUSTER, subscription("exporter-b")).groupAssignment();

        assertThat(assignment.get("exporter-b").partitions()).hasSize(3);
    }

    private static GroupSubscription subscription(String... members) {
        var subscriptions = new HashMap<String, Subscription>();
        for (String member : members) {
            subscriptions.put(member, new Subscription(List.of("payments.events", "accounts.events")));
        }
        return new GroupSubscription(Map.copyOf(subscriptions));
    }

    private static PartitionInfo partition(String topic, int partition) {
        return new PartitionInfo(topic, partition, BROKER, new Node[] {BROKER}, new Node[] {BROKER});
    }
}
