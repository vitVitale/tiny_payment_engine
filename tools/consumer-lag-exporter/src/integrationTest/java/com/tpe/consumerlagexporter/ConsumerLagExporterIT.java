package com.tpe.consumerlagexporter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.tpe.observability.test.PrometheusScrape;
import com.tpe.observability.test.TelemetryAssertions;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The application with one instance (it wins the election alone): a stalled group's lag on
 * {@code /actuator/prometheus} under the names and labels of the telemetry contract (26 §4.1).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ConsumerLagExporterIT {

    private static final String TOPIC = "exporter-it.events";
    private static final String GROUP = "exporter-it-consumer";

    @Autowired
    PrometheusMeterRegistry prometheus;

    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void kafka(DynamicPropertyRegistry registry) {
        registry.add("tpe.consumer-lag-exporter.bootstrap-servers", Broker::bootstrapServers);
        registry.add("tpe.consumer-lag-exporter.group", () -> "consumer-lag-exporter-app-it");
        registry.add("tpe.consumer-lag-exporter.interval", () -> "500ms");
    }

    @BeforeAll
    static void stalledGroup() throws Exception {
        Broker.createTopic(TOPIC, 1);
        Instant old = Instant.now().minusSeconds(120);
        Broker.produce(TOPIC, 0, old, old.plusSeconds(1));
        Broker.commit(GROUP, new TopicPartition(TOPIC, 0), 0);
    }

    @Test
    void aStalledGroupsLagIsScrapedUnderTheContractNamesAndLabels() {
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
            PrometheusScrape scrape = PrometheusScrape.parse(prometheus.scrape());
            var labels = Map.of("topic", TOPIC, "group", GROUP, "partition", "0");
            assertThat(value(scrape, "tpe_consumer_lag_seconds", labels)).isGreaterThanOrEqualTo(120);
            assertThat(value(scrape, "tpe_consumer_lag_records", labels)).isEqualTo(2);
            TelemetryAssertions.assertThat(scrape)
                    .hasMeterWithTags(LagMetrics.SECONDS, "topic", "group", "partition")
                    .hasMeterWithTags(LagMetrics.RECORDS, "topic", "group", "partition")
                    .satisfiesTelemetryContract();
        });
    }

    @Test
    void readinessIncludesKafka() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            String body = client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port
                    + "/actuator/health/readiness?show-details=always")).build(),
                    HttpResponse.BodyHandlers.ofString()).body();
            assertThat(body).contains("\"status\":\"UP\"");
        }
        assertThat(List.of(readinessGroup.split(","))).contains("kafka");
    }

    @Value("${management.endpoint.health.group.readiness.include}")
    String readinessGroup;

    private static double value(PrometheusScrape scrape, String name, Map<String, String> labels) {
        return scrape.series().stream()
                .filter(series -> series.name().equals(name))
                .filter(series -> series.labels().entrySet().containsAll(labels.entrySet()))
                .mapToDouble(PrometheusScrape.Series::value).findFirst()
                .orElseThrow(() -> new AssertionError("no " + name + labels));
    }
}
