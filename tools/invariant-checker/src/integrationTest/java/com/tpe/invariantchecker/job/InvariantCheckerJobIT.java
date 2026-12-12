package com.tpe.invariantchecker.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.tpe.observability.test.PrometheusScrape;
import com.tpe.observability.test.TelemetryAssertions;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.UUID;
import java.util.regex.Pattern;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * The job of specs/26-observability.md §12 against PostgreSQL set up by the deployment's own
 * {@code deploy/postgres/init.sql}, each schema migrated by its service's role: it reads through the read-only role,
 * publishes its metrics on {@code /actuator/prometheus}, and a check whose database is down publishes no success. The
 * ledger's URL is a closed port; payments and csm are up, with one stuck payment seeded.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("local")
class InvariantCheckerJobIT {

    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.6-alpine")
            .withCopyFileToContainer(MountableFile.forHostPath(repository("deploy/postgres/init.sql")),
                    "/docker-entrypoint-initdb.d/init.sql");
    private static final UUID STUCK = UUID.randomUUID();

    static {
        POSTGRES.start();
        migrate("payments", "payment-orchestrator", Map.of());
        migrate("ledger", "ledger-service", Map.of("bankCode", "10010010"));
        migrate("csm", "csm-gateway", Map.of());
        try (Connection payments = DriverManager.getConnection(url("payments"), "payments", "payments-local");
                var statement = payments.prepareStatement("""
                        INSERT INTO payments (payment_id, direction, state, on_us, tx_id, uetr, end_to_end_id,
                          amount_minor, currency, debtor_name, debtor_iban, debtor_agent_bic, creditor_name,
                          creditor_iban, creditor_agent_bic, accepted_at, created_at, updated_at)
                        VALUES (?, 'OUTGOING', 'SENT_TO_CSM', false, 'TXSTUCK', ?, 'E2E', 100, 'EUR', 'Payer',
                          'DE00PAYER', 'TPEBDEFFXXX', 'Payee', 'DE00PAYEE', 'PEERDEFFXXX', now() - interval '2 hours',
                          now(), now())""")) {
            statement.setObject(1, STUCK);
            statement.setObject(2, UUID.randomUUID());
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void databases(DynamicPropertyRegistry registry) {
        for (String database : new String[] {"payments", "csm"}) {
            registry.add("tpe.invariant-checker." + database + ".url", () -> url(database));
        }
        registry.add("tpe.invariant-checker.ledger.url", () -> "jdbc:postgresql://127.0.0.1:1/ledger");
        registry.add("tpe.invariant-checker.connection-timeout", () -> "1s");
    }

    @LocalServerPort
    private int port;

    @Test
    void aCompletedCheckPublishesItsViolationsAndWhen() {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            String metrics = prometheus();
            assertThat(gauge(metrics, "tpe_invariant_violations", "INV-11")).hasValue(1.0);
            assertThat(gauge(metrics, "tpe_invariant_violations", "INV-7")).hasValue(0.0);
            assertThat(gauge(metrics, "tpe_invariant_last_success_timestamp_seconds", "INV-7").orElseThrow())
                    .isGreaterThan(System.currentTimeMillis() / 1000.0 - 60);
        });
    }

    @Test
    void itsMetricsFollowTheTelemetryContract() {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> TelemetryAssertions
                .assertThat(PrometheusScrape.parse(prometheus()))
                .hasMeterWithTags(CheckRunner.VIOLATIONS, "check")
                .hasMeterWithTags(CheckRunner.LAST_SUCCESS, "check")
                .hasMeterWithTags(CheckRunner.DURATION, "check")
                .satisfiesTelemetryContract());
    }

    @Test
    void aCheckWhoseDatabaseIsDownPublishesNoSuccessButIsTimed() throws Exception {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            String metrics = prometheus();
            assertThat(gauge(metrics, "tpe_invariant_check_duration_seconds_count", "INV-1").orElseThrow())
                    .isGreaterThanOrEqualTo(1);
            assertThat(gauge(metrics, "tpe_invariant_check_duration_seconds_count", "INV-3").orElseThrow())
                    .isGreaterThanOrEqualTo(1);
        });
        String metrics = prometheus();
        for (String check : new String[] {"INV-1", "INV-2", "INV-12", "INV-3", "INV-4"}) {
            assertThat(gauge(metrics, "tpe_invariant_last_success_timestamp_seconds", check)).as(check).hasValue(0);
            assertThat(gauge(metrics, "tpe_invariant_violations", check).orElseThrow()).as(check).isNaN();
        }
    }

    @Test
    void theRoleOfTheDeploymentReadsEveryServiceTableAndWritesNothing() throws SQLException {
        for (String database : new String[] {"payments", "ledger", "csm"}) {
            try (Connection connection = readOnly(database); var statement = connection.createStatement()) {
                try (var rs = statement.executeQuery("SELECT count(*) FROM flyway_schema_history")) {
                    assertThat(rs.next()).isTrue();
                }
                assertThatThrownBy(() -> statement.execute("DELETE FROM outbox")).as(database)
                        .isInstanceOf(SQLException.class).hasMessageContaining("read-only transaction");
            }
        }
        try (Connection connection = readOnly("payments"); var statement = connection.createStatement()) {
            statement.execute("SET SESSION CHARACTERISTICS AS TRANSACTION READ WRITE");
            assertThatThrownBy(() -> statement.execute("DELETE FROM outbox")).isInstanceOf(SQLException.class)
                    .hasMessageContaining("permission denied");
        }
    }

    @Test
    void outsideTheLocalProfileItNeverReadsAPrimary() throws SQLException {
        var properties = properties(false);
        try (var databases = new StandbyDatabases(properties, false)) {
            assertThatThrownBy(databases::payments).isInstanceOf(SQLException.class)
                    .hasMessageContaining("not a standby");
        }
        assertThatIllegalStateException().isThrownBy(() -> new StandbyDatabases(properties(true), false))
                .withMessageContaining("local profile only");
    }

    // ----

    private String prometheus() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/prometheus"))
                    .build(), HttpResponse.BodyHandlers.ofString()).body();
        }
    }

    /** The sample of {@code name} with label {@code check="<check>"}, if the scrape has one. */
    private static OptionalDouble gauge(String metrics, String name, String check) {
        var matcher = Pattern.compile("(?m)^" + name + "\\{[^}]*check=\"" + Pattern.quote(check)
                + "\"[^}]*} (\\S+)$").matcher(metrics);
        return matcher.find() ? OptionalDouble.of(Double.parseDouble(matcher.group(1))) : OptionalDouble.empty();
    }

    private static InvariantCheckerProperties properties(boolean allowPrimary) {
        var database = new InvariantCheckerProperties.Database(url("payments"), "invariant_checker",
                "invariant_checker-local");
        return new InvariantCheckerProperties(allowPrimary, Duration.ofSeconds(5), database, database, database,
                Duration.ofDays(1), Duration.ofHours(1), Duration.ofSeconds(35), Duration.ofSeconds(2),
                Duration.ofSeconds(3), Duration.ofMillis(1_200), Map.of());
    }

    private static Connection readOnly(String database) throws SQLException {
        return DriverManager.getConnection(url(database), "invariant_checker", "invariant_checker-local");
    }

    /** As the service runs its migrations: as its own role, the owner of its database (init.sql). */
    private static void migrate(String database, String service, Map<String, String> placeholders) {
        Flyway.configure()
                .dataSource(url(database), database, database + "-local")
                .locations("filesystem:" + repository("services/" + service + "/src/main/resources/db/migration"),
                        "filesystem:" + repository("libs/messaging/src/main/resources/db/migration/messaging"))
                .placeholders(placeholders)
                .configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
                .load()
                .migrate();
    }

    private static Path repository(String path) {
        return Path.of("../../" + path).toAbsolutePath().normalize();
    }

    private static String url(String database) {
        return POSTGRES.getJdbcUrl().replaceFirst("/[^/?]+(\\?|$)", "/" + database + "$1");
    }
}
