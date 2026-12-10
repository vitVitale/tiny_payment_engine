package com.tpe.invariantchecker;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * The checks of the production job (specs/26-observability.md §12) on the schedule of specs/25-service-levels.md §6:
 * the system tests' own checks (20 §3) over the {@link Populations} and the production evidence of
 * {@link GatewayJournal} and {@link OrchestratorOutbox}. INV-8 and INV-9 are not in 25 §6; INV-10 waits for the UC-12
 * reconciliation and INV-13 for the notifications track.
 */
public final class ProductionChecks {

    private static final Duration EVERY_MINUTE = Duration.ofMinutes(1);
    private static final Duration EVERY_5_MINUTES = Duration.ofMinutes(5);
    private static final Duration HOURLY = Duration.ofHours(1);

    /** The databases a check reads, each opened for the one run and closed after it. */
    public interface Databases {

        Connection payments() throws SQLException;

        Connection ledger() throws SQLException;

        Connection gateway() throws SQLException;
    }

    /**
     * The windows and tolerances of the checks.
     *
     * @param lookback how far back the windowed checks look; below the outbox retention of 7 days
     * @param quiescence how old a payment must be before every asynchronous step of it is due (25 §6: no
     *     {@code ACTIVE} memo older than 1 h for a final payment)
     * @param actionOverdue payment-orchestrator's {@code tpe.runner.lease + tpe.runner.max-backoff}
     * @param transmissionOverdue csm-gateway's {@code tpe.csm.transmit.lease + tpe.csm.transmit.poll-interval}
     * @param answerOverdue csm-gateway's {@code tpe.csm.answer-transmit-window} plus {@code transmissionOverdue}
     * @param transmissionInFlight how long after its start the gateway may record a {@code pacs.008} delivered:
     *     csm-gateway's {@code tpe.csm.timeouts.connect + read}, plus headroom for the write of its delivery
     */
    public record Settings(Duration lookback, Duration quiescence, Duration actionOverdue,
            Duration transmissionOverdue, Duration answerOverdue, Duration transmissionInFlight) {

        public Settings {
            Objects.requireNonNull(lookback, "lookback");
            Objects.requireNonNull(quiescence, "quiescence");
            Objects.requireNonNull(actionOverdue, "actionOverdue");
            Objects.requireNonNull(transmissionOverdue, "transmissionOverdue");
            Objects.requireNonNull(answerOverdue, "answerOverdue");
            Objects.requireNonNull(transmissionInFlight, "transmissionInFlight");
            if (quiescence.compareTo(lookback) >= 0) {
                throw new IllegalArgumentException("quiescence " + quiescence + " leaves no window in " + lookback);
            }
        }
    }

    /** What a check does: its violations now. */
    @FunctionalInterface
    public interface Body {
        List<Violation> run(Databases databases, Settings settings) throws SQLException;
    }

    /** One check: the {@code check} label of its metrics, how often it runs (25 §6), and what it does. */
    public record Check(String name, Duration interval, Body body) {

        public Check {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(interval, "interval");
            Objects.requireNonNull(body, "body");
        }

        public List<Violation> run(Databases databases, Settings settings) throws SQLException {
            return body.run(databases, settings);
        }
    }

    public static final List<Check> ALL = List.of(
            new Check("INV-1", EVERY_5_MINUTES, (db, s) -> ledger(db, LedgerInvariants::entriesBalance)),
            new Check("INV-2", EVERY_5_MINUTES, (db, s) -> ledger(db, LedgerInvariants::noNegativeBalances)),
            new Check("INV-12", EVERY_5_MINUTES,
                    (db, s) -> ledger(db, LedgerInvariants::balancesMatchPostingsAndHolds)),
            new Check("INV-3", EVERY_5_MINUTES, ProductionChecks::holds),
            new Check("INV-4", EVERY_5_MINUTES, ProductionChecks::pendingCredits),
            new Check("INV-11", EVERY_MINUTE, ProductionChecks::nothingStuck),
            new Check("INV-7", HOURLY, ProductionChecks::finalEvents),
            new Check("INV-5", HOURLY, ProductionChecks::noTransmissionAfterSendBy),
            new Check("INV-6", HOURLY, ProductionChecks::oneAnswerPerIncoming));

    private ProductionChecks() {}

    @FunctionalInterface
    private interface LedgerCheck {
        List<Violation> check(Connection ledger, Scope scope) throws SQLException;
    }

    private static List<Violation> ledger(Databases databases, LedgerCheck check) throws SQLException {
        try (Connection ledger = databases.ledger()) {
            return check.check(ledger, Scope.all());
        }
    }

    private static List<Violation> holds(Databases databases, Settings settings) throws SQLException {
        try (Connection payments = databases.payments(); Connection ledger = databases.ledger()) {
            return PaymentInvariants.holdsMatchOutcomes(payments, ledger, settled(payments, settings));
        }
    }

    private static List<Violation> pendingCredits(Databases databases, Settings settings) throws SQLException {
        try (Connection payments = databases.payments(); Connection ledger = databases.ledger()) {
            return PaymentInvariants.pendingCreditsMatchOutcomes(payments, ledger, settled(payments, settings));
        }
    }

    /** The settled window and, however young, every payment whose action is overdue now. */
    private static List<Violation> nothingStuck(Databases databases, Settings settings) throws SQLException {
        var violations = new ArrayList<Violation>();
        try (Connection payments = databases.payments()) {
            var ids = new LinkedHashSet<UUID>(settled(payments, settings));
            ids.addAll(Populations.overdueActions(payments, settings.actionOverdue()));
            violations.addAll(PaymentInvariants.nothingStuck(payments, ids, settings.actionOverdue()));
        }
        try (Connection gateway = databases.gateway()) {
            violations.addAll(CsmInvariants.gatewayNothingStuck(gateway, Populations.pendingTransmissions(gateway),
                    settings.transmissionOverdue()));
            violations.addAll(CsmInvariants.gatewayIncomingNothingStuck(gateway, Populations.openIncoming(gateway),
                    settings.answerOverdue()));
        }
        return violations;
    }

    private static List<Violation> finalEvents(Databases databases, Settings settings) throws SQLException {
        try (Connection payments = databases.payments()) {
            List<UUID> ids = settled(payments, settings);
            return EventInvariants.finalEvents(PaymentInvariants.states(payments, ids),
                    OrchestratorOutbox.finalEvents(payments, ids, settings.lookback()));
        }
    }

    private static List<Violation> noTransmissionAfterSendBy(Databases databases, Settings settings)
            throws SQLException {
        try (Connection gateway = databases.gateway()) {
            return CsmInvariants.noTransmissionAfterSendBy(gateway,
                    GatewayJournal.deliveredTransmissions(gateway, settings.lookback()),
                    settings.transmissionInFlight());
        }
    }

    private static List<Violation> oneAnswerPerIncoming(Databases databases, Settings settings) throws SQLException {
        try (Connection payments = databases.payments(); Connection gateway = databases.gateway()) {
            List<UUID> ids = settled(payments, settings);
            return CsmInvariants.oneAnswerPerIncoming(payments,
                    GatewayJournal.answers(gateway, Populations.incomingTransactions(payments, ids)), ids);
        }
    }

    private static List<UUID> settled(Connection payments, Settings settings) throws SQLException {
        return Populations.settledWindow(payments, settings.lookback(), settings.quiescence());
    }
}
