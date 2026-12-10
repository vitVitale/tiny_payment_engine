package com.tpe.consumerlagexporter;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * Time-based consumer lag (specs/26-observability.md §10): the instance that wins the {@link Election} reads the lag
 * of every consumer group every {@code tpe.consumer-lag-exporter.interval} and exposes it on
 * {@code /actuator/prometheus}.
 */
@SpringBootApplication
@EnableConfigurationProperties(LagExporterProperties.class)
public class ConsumerLagExporterApplication {

    private static final Logger log = LoggerFactory.getLogger(ConsumerLagExporterApplication.class);
    private static final Duration KAFKA_HEALTH_TIMEOUT = Duration.ofSeconds(5);

    public static void main(String[] args) {
        SpringApplication.run(ConsumerLagExporterApplication.class, args);
    }

    /** Readiness includes Kafka (00 §11): the cluster answers within the timeout. */
    @Bean
    HealthIndicator kafka(Admin admin) {
        return () -> {
            try {
                String cluster = admin.describeCluster().clusterId().get(KAFKA_HEALTH_TIMEOUT.toMillis(),
                        TimeUnit.MILLISECONDS);
                return Health.up().withDetail("clusterId", cluster).build();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Health.down(e).build();
            } catch (ExecutionException | TimeoutException e) {
                return Health.down(e).build();
            }
        };
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    LagMetrics lagMetrics(MeterRegistry registry) {
        return new LagMetrics(registry);
    }

    @Bean(destroyMethod = "close")
    Admin admin(LagExporterProperties properties) {
        return Admin.create(properties.clientConfig());
    }

    @Bean(destroyMethod = "close")
    KafkaConsumer<byte[], byte[]> lagRecordReader(LagExporterProperties properties) {
        return new KafkaConsumer<>(LagReader.readerConfig(properties.clientConfig()));
    }

    @Bean
    LagReader lagReader(Admin admin, KafkaConsumer<byte[], byte[]> lagRecordReader, LagExporterProperties properties,
            Clock clock) {
        return new LagReader(admin, lagRecordReader, properties.group(), properties.readTimeout(), clock);
    }

    @Bean
    Election election(LagExporterProperties properties, LagMetrics metrics) {
        return new Election(properties, metrics::elected);
    }

    @Bean
    ThreadPoolTaskScheduler lagExportScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("lag-export-");
        scheduler.setWaitForTasksToCompleteOnShutdown(false);
        return scheduler;
    }

    /**
     * Every interval from the start of the last read (a read that overruns delays the next, never overlaps it), on
     * the active instance only.
     */
    @Bean
    SmartLifecycle lagExport(ThreadPoolTaskScheduler lagExportScheduler, LagReader reader, LagMetrics metrics,
            LagExporterProperties properties) {
        return new SmartLifecycle() {

            private ScheduledFuture<?> scheduled;

            @Override
            public synchronized void start() {
                scheduled = lagExportScheduler.scheduleAtFixedRate(() -> export(reader, metrics),
                        properties.interval());
            }

            @Override
            public synchronized void stop() {
                if (scheduled != null) {
                    scheduled.cancel(false);
                    scheduled = null;
                }
            }

            @Override
            public synchronized boolean isRunning() {
                return scheduled != null;
            }
        };
    }

    private static void export(LagReader reader, LagMetrics metrics) {
        if (!metrics.active()) {
            return;
        }
        try {
            metrics.publishIfActive(reader.read());
        } catch (InterruptedException e) {
            metrics.forget();
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            metrics.forget();
            log.error("Consumer lag read failed; no lag series until the next read succeeds", e);
        }
    }
}
