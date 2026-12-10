package com.tpe.consumerlagexporter;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The exporter's configuration (specs/26-observability.md §10).
 *
 * @param bootstrapServers the Kafka cluster whose consumer groups it observes
 * @param group its own consumer group: the instances' election, never committed to
 * @param interval how often the active instance reads the lag
 * @param readTimeout how long a read waits for the record at a committed offset before it leaves that partition's
 *     seconds out of the round
 * @param sessionTimeout how long a stopped active instance holds the election before the other takes over
 * @param client further Kafka client properties, the security settings of ADR-015 among them
 */
@ConfigurationProperties("tpe.consumer-lag-exporter")
public record LagExporterProperties(
        String bootstrapServers,
        @DefaultValue("consumer-lag-exporter") String group,
        @DefaultValue("10s") Duration interval,
        @DefaultValue("5s") Duration readTimeout,
        @DefaultValue("10s") Duration sessionTimeout,
        Map<String, String> client) {

    public LagExporterProperties {
        Objects.requireNonNull(bootstrapServers, "tpe.consumer-lag-exporter.bootstrap-servers");
        client = client == null ? Map.of() : Map.copyOf(client);
    }

    /** The settings every Kafka client of the exporter starts from: {@link #client} and the bootstrap servers. */
    Map<String, Object> clientConfig() {
        var config = new HashMap<String, Object>(client);
        config.put("bootstrap.servers", bootstrapServers);
        return config;
    }
}
