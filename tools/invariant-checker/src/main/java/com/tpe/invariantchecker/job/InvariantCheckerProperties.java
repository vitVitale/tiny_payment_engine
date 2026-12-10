package com.tpe.invariantchecker.job;

import com.tpe.invariantchecker.ProductionChecks;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The job's configuration (specs/26-observability.md §12). The windows and tolerances default to the services'
 * production values; the databases are the standbys, read through the deployment's read-only role.
 *
 * @param allowPrimary read a database that is not a standby: the {@code local} profile only, where there is none
 * @param connectionTimeout how long a check waits for a connection before it fails to run
 * @param payments payment-orchestrator's database
 * @param ledger ledger-service's database
 * @param csm csm-gateway's database
 * @param admin the base URL of each service's admin API, by service name
 */
@ConfigurationProperties("tpe.invariant-checker")
public record InvariantCheckerProperties(
        @DefaultValue("false") boolean allowPrimary,
        @DefaultValue("10s") Duration connectionTimeout,
        Database payments,
        Database ledger,
        Database csm,
        @DefaultValue("24h") Duration lookback,
        @DefaultValue("1h") Duration quiescence,
        @DefaultValue("35s") Duration actionOverdue,
        @DefaultValue("2050ms") Duration transmissionOverdue,
        @DefaultValue("3050ms") Duration answerOverdue,
        @DefaultValue("2s") Duration transmissionInFlight,
        Map<String, URI> admin) {

    /** A database: a standby of the service's, and the read-only role of the deployment (not the service's own). */
    public record Database(String url, String username, String password) {

        public Database {
            Objects.requireNonNull(url, "url");
            Objects.requireNonNull(username, "username");
        }
    }

    public InvariantCheckerProperties {
        Objects.requireNonNull(payments, "tpe.invariant-checker.payments");
        Objects.requireNonNull(ledger, "tpe.invariant-checker.ledger");
        Objects.requireNonNull(csm, "tpe.invariant-checker.csm");
        admin = admin == null ? Map.of() : Map.copyOf(admin);
    }

    ProductionChecks.Settings settings() {
        return new ProductionChecks.Settings(lookback, quiescence, actionOverdue, transmissionOverdue, answerOverdue,
                transmissionInFlight);
    }
}
