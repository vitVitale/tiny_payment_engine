package com.tpe.consumerlagexporter;

import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.GroupProtocol;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.InterruptException;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * Membership of the exporter's own group (26 §10): the instance the {@link SingleActiveAssignor} gives the subscribed
 * partitions to is active. It subscribes to every topic but Kafka's internal ones, pauses what it is given and never
 * commits. Stopping leaves the group, so the other instance takes over at once; a crash, after the session timeout.
 */
final class Election implements SmartLifecycle {

    /** Every topic but Kafka's internal {@code __*} ones. */
    static final Pattern TOPICS = Pattern.compile("^(?!__).*");

    private static final Logger log = LoggerFactory.getLogger(Election.class);
    private static final Duration POLL = Duration.ofMillis(500);
    private static final Duration RESTART = Duration.ofSeconds(5);

    private final Map<String, Object> config;
    private final Consumer<Boolean> onChange;
    private volatile KafkaConsumer<byte[], byte[]> consumer;
    private volatile Thread thread;
    private volatile boolean running;

    /**
     * @param onChange told {@code true} when this instance wins the election, {@code false} when it loses it
     */
    Election(LagExporterProperties properties, Consumer<Boolean> onChange) {
        Map<String, Object> config = properties.clientConfig();
        config.put(ConsumerConfig.GROUP_ID_CONFIG, properties.group());
        config.put(ConsumerConfig.GROUP_PROTOCOL_CONFIG, GroupProtocol.CLASSIC.name());
        config.put(ConsumerConfig.PARTITION_ASSIGNMENT_STRATEGY_CONFIG, SingleActiveAssignor.class.getName());
        config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        config.put(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, (int) properties.sessionTimeout().toMillis());
        config.put(ConsumerConfig.HEARTBEAT_INTERVAL_MS_CONFIG, (int) properties.sessionTimeout().toMillis() / 3);
        config.put(ConsumerConfig.METADATA_MAX_AGE_CONFIG, 60_000);
        config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
        config.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
        this.config = Map.copyOf(config);
        this.onChange = onChange;
    }

    @Override
    public synchronized void start() {
        running = true;
        thread = Thread.ofPlatform().name("lag-exporter-election").start(this::run);
    }

    @Override
    public synchronized void stop() {
        if (thread == null) {
            return;
        }
        running = false;
        KafkaConsumer<byte[], byte[]> member = consumer;
        if (member != null) {
            member.wakeup();
        }
        thread.interrupt();
        try {
            thread.join(Duration.ofSeconds(30));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        thread = null;
    }

    @Override
    public synchronized boolean isRunning() {
        return thread != null;
    }

    /** Joins the group until stopped; a member that fails is closed (leaving the group) and a new one joins. */
    private void run() {
        while (running) {
            if (!member() && running) {
                try {
                    Thread.sleep(RESTART);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    /** @return whether it ended because the election is stopping */
    private boolean member() {
        var listener = new ConsumerRebalanceListener() {

            @Override
            public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
                onChange.accept(false);
            }

            @Override
            public void onPartitionsLost(Collection<TopicPartition> partitions) {
                onChange.accept(false);
            }

            @Override
            public void onPartitionsAssigned(Collection<TopicPartition> partitions) {
                consumer.pause(consumer.assignment());
                boolean active = !consumer.assignment().isEmpty();
                log.info("Consumer lag exporter election: {}", active ? "active" : "standby");
                onChange.accept(active);
            }
        };
        consumer = new KafkaConsumer<>(config);
        try (KafkaConsumer<byte[], byte[]> member = consumer) {
            member.subscribe(TOPICS, listener);
            while (running) {
                member.poll(POLL);
            }
            return true;
        } catch (WakeupException | InterruptException e) {
            // stopping: close leaves the group
            return true;
        } catch (RuntimeException e) {
            log.error("Consumer lag exporter election failed; this instance is standby until it rejoins", e);
            return false;
        } finally {
            consumer = null;
            onChange.accept(false);
        }
    }
}
