package com.tpe.consumerlagexporter;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.GroupListing;
import org.apache.kafka.clients.admin.ListConsumerGroupOffsetsSpec;
import org.apache.kafka.clients.admin.ListGroupsOptions;
import org.apache.kafka.clients.admin.ListOffsetsOptions;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.IsolationLevel;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The lag of every consumer group (specs/25-service-levels.md §11, 26 §10): from each group's committed offsets, the
 * records after it and the age of the record at it, read with a consumer of no group that never commits. Lag is never
 * derived from offset differences: a stalled consumer's lag grows with wall time even when nothing new arrives. A
 * committed offset at the end (last stable offset, the consumers read committed) is caught up: 0 seconds.
 */
public final class LagReader {

    private static final Logger log = LoggerFactory.getLogger(LagReader.class);
    private static final Duration POLL = Duration.ofMillis(200);
    private static final Duration ADMIN_TIMEOUT = Duration.ofSeconds(30);

    /** A committed offset of a partition. */
    private record Position(TopicPartition partition, long offset) {}

    /**
     * What the reads found: the timestamp of the record at each position read in time, and the positions where only
     * transaction markers or aborted records were left before the end (caught up). A position in neither timed out.
     */
    private record Found(Map<Position, Instant> timestamps, Set<Position> caughtUp) {

        Found() {
            this(new HashMap<>(), new HashSet<>());
        }
    }

    private final Admin admin;
    private final Consumer<byte[], byte[]> reader;
    private final String ownGroup;
    private final Duration readTimeout;
    private final Clock clock;

    /**
     * The configuration of the reader: no {@code group.id}, so it cannot commit and observing a group never moves it;
     * {@code read_committed} as the services consume; a committed offset expired by retention reads the oldest record
     * left.
     */
    public static Map<String, Object> readerConfig(Map<String, Object> client) {
        var config = new HashMap<String, Object>(client);
        config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        config.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
        config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
        config.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
        return config;
    }

    /**
     * @param reader a consumer of {@link #readerConfig}
     * @param ownGroup the exporter's election group, not observed
     */
    public LagReader(Admin admin, Consumer<byte[], byte[]> reader, String ownGroup, Duration readTimeout, Clock clock) {
        this.admin = admin;
        this.reader = reader;
        this.ownGroup = ownGroup;
        this.readTimeout = readTimeout;
        this.clock = clock;
    }

    /** The lag of every partition with a committed offset, of every consumer group but the exporter's own. */
    public List<PartitionLag> read() throws InterruptedException, ExecutionException, TimeoutException {
        Map<String, Map<TopicPartition, OffsetAndMetadata>> committed = committedOffsets();
        Set<TopicPartition> partitions = committed.values().stream().flatMap(offsets -> offsets.keySet().stream())
                .collect(Collectors.toSet());
        if (partitions.isEmpty()) {
            return List.of();
        }
        Map<TopicPartition, Long> ends = endOffsets(partitions);
        Map<TopicPartition, NavigableSet<Long>> behind = new HashMap<>();
        committed.values().forEach(offsets -> offsets.forEach((partition, offset) -> {
            if (offset.offset() < ends.get(partition)) {
                behind.computeIfAbsent(partition, p -> new TreeSet<>()).add(offset.offset());
            }
        }));
        Found found = timestamps(behind, ends);
        Instant now = clock.instant();

        var lags = new ArrayList<PartitionLag>();
        committed.forEach((group, offsets) -> offsets.forEach((partition, offset) -> {
            long records = Math.max(0, ends.get(partition) - offset.offset());
            OptionalDouble seconds = records == 0 ? OptionalDouble.of(0) : age(found,
                    new Position(partition, offset.offset()), now);
            lags.add(new PartitionLag(partition.topic(), group, partition.partition(), records, seconds));
        }));
        return lags;
    }

    private static OptionalDouble age(Found found, Position position, Instant now) {
        if (found.caughtUp().contains(position)) {
            return OptionalDouble.of(0);
        }
        Instant timestamp = found.timestamps().get(position);
        return timestamp == null ? OptionalDouble.empty()
                : OptionalDouble.of(Math.max(0, Duration.between(timestamp, now).toMillis()) / 1000.0);
    }

    private Map<String, Map<TopicPartition, OffsetAndMetadata>> committedOffsets()
            throws InterruptedException, ExecutionException, TimeoutException {
        List<String> groups = admin.listGroups(ListGroupsOptions.forConsumerGroups()).all()
                .get(ADMIN_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).stream().map(GroupListing::groupId)
                .filter(group -> !group.equals(ownGroup)).sorted().toList();
        if (groups.isEmpty()) {
            return Map.of();
        }
        Map<String, Map<TopicPartition, OffsetAndMetadata>> offsets = admin.listConsumerGroupOffsets(groups.stream()
                .collect(Collectors.toMap(Function.identity(), group -> new ListConsumerGroupOffsetsSpec()))).all()
                .get(ADMIN_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        var committed = new HashMap<String, Map<TopicPartition, OffsetAndMetadata>>();
        offsets.forEach((group, partitions) -> {
            var present = new HashMap<TopicPartition, OffsetAndMetadata>();
            partitions.forEach((partition, offset) -> {
                if (offset != null) {
                    present.put(partition, offset);
                }
            });
            if (!present.isEmpty()) {
                committed.put(group, present);
            }
        });
        return committed;
    }

    private Map<TopicPartition, Long> endOffsets(Set<TopicPartition> partitions)
            throws InterruptedException, ExecutionException, TimeoutException {
        return admin.listOffsets(partitions.stream().collect(Collectors.toMap(Function.identity(),
                        partition -> OffsetSpec.latest())), new ListOffsetsOptions(IsolationLevel.READ_COMMITTED))
                .all().get(ADMIN_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).entrySet().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, end -> end.getValue().offset()));
    }

    /**
     * The timestamp of the first record at or after each wanted offset: a compacted or expired record's successor, the
     * oldest unconsumed one. Several groups behind on one partition are read in rounds, one offset per partition each.
     */
    private Found timestamps(Map<TopicPartition, NavigableSet<Long>> wanted, Map<TopicPartition, Long> ends) {
        var found = new Found();
        var remaining = new HashMap<TopicPartition, NavigableSet<Long>>(wanted);
        while (!remaining.isEmpty()) {
            Map<TopicPartition, Long> round = remaining.entrySet().stream()
                    .collect(Collectors.toMap(Map.Entry::getKey, entry -> entry.getValue().pollFirst()));
            remaining.values().removeIf(Set::isEmpty);
            readRound(round, ends, found);
        }
        return found;
    }

    private void readRound(Map<TopicPartition, Long> round, Map<TopicPartition, Long> ends, Found found) {
        reader.assign(round.keySet());
        reader.resume(reader.paused());
        round.forEach(reader::seek);
        Set<TopicPartition> open = new HashSet<>(round.keySet());
        long deadline = System.nanoTime() + readTimeout.toNanos();
        while (!open.isEmpty() && System.nanoTime() < deadline) {
            ConsumerRecords<byte[], byte[]> records = reader.poll(POLL);
            for (TopicPartition partition : Set.copyOf(open)) {
                long offset = round.get(partition);
                for (ConsumerRecord<byte[], byte[]> record : records.records(partition)) {
                    if (record.offset() >= offset) {
                        found.timestamps().put(new Position(partition, offset),
                                Instant.ofEpochMilli(record.timestamp()));
                        open.remove(partition);
                        reader.pause(Set.of(partition));
                        break;
                    }
                }
                if (open.contains(partition) && reader.position(partition) >= ends.get(partition)) {
                    // only transaction markers or aborted records up to the end: nothing left to consume
                    found.caughtUp().add(new Position(partition, offset));
                    open.remove(partition);
                    reader.pause(Set.of(partition));
                }
            }
        }
        open.forEach(partition -> log.warn("No record read at offset {} of {} within {}; its lag seconds are left out "
                + "of this round", round.get(partition), partition, readTimeout));
    }
}
