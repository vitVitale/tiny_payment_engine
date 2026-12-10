package com.tpe.consumerlagexporter;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.apache.kafka.clients.consumer.ConsumerPartitionAssignor;
import org.apache.kafka.common.Cluster;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;

/**
 * The election of the exporter's instances (specs/26-observability.md §10: one active by Kafka group membership):
 * every subscribed partition to one member, none to the others. The member that holds partitions is the active one;
 * it pauses them and never reads or commits there. When it leaves the group, or its session times out, the rebalance
 * gives everything to another. The first member by id, so the choice is the same on every leader.
 */
public final class SingleActiveAssignor implements ConsumerPartitionAssignor {

    @Override
    public GroupAssignment assign(Cluster metadata, GroupSubscription groupSubscription) {
        Map<String, Subscription> members = groupSubscription.groupSubscription();
        List<TopicPartition> partitions = members.values().stream()
                .flatMap(subscription -> subscription.topics().stream())
                .collect(Collectors.toCollection(TreeSet::new)).stream()
                .flatMap(topic -> metadata.partitionsForTopic(topic).stream())
                .map(SingleActiveAssignor::topicPartition)
                .sorted(Comparator.comparing(TopicPartition::topic).thenComparingInt(TopicPartition::partition))
                .toList();
        String active = members.keySet().stream().min(Comparator.naturalOrder()).orElse(null);
        return new GroupAssignment(members.keySet().stream().collect(Collectors.toMap(member -> member,
                member -> new Assignment(Objects.equals(member, active) ? partitions : List.of()))));
    }

    @Override
    public String name() {
        return "tpe-single-active";
    }

    private static TopicPartition topicPartition(PartitionInfo info) {
        return new TopicPartition(info.topic(), info.partition());
    }
}
