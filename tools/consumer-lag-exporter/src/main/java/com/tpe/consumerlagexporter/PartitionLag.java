package com.tpe.consumerlagexporter;

import java.util.Objects;
import java.util.OptionalDouble;

/**
 * The lag of one consumer group on one partition (25 §11).
 *
 * @param records the records after the committed offset: the end offset (last stable) minus the committed one
 * @param seconds now minus the timestamp of the record at the committed offset, 0 when caught up; empty when that
 *     record could not be read in time
 */
public record PartitionLag(String topic, String group, int partition, long records, OptionalDouble seconds) {

    public PartitionLag {
        Objects.requireNonNull(topic, "topic");
        Objects.requireNonNull(group, "group");
        Objects.requireNonNull(seconds, "seconds");
    }
}
