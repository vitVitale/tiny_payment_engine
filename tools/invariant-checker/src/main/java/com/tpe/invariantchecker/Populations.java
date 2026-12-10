package com.tpe.invariantchecker;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * What the production job checks (specs/26-observability.md §12). A system test knows its own payments and waits for
 * quiescence; the job has neither, so it takes the payments of a window old enough to have settled, plus whatever is
 * overdue now. Each method gives the input of a check of {@link PaymentInvariants}, {@link CsmInvariants} or
 * {@link EventInvariants}: the checks themselves are the system tests' own (20 §3).
 */
public final class Populations {

    private static final String SETTLED_WINDOW = """
            SELECT payment_id FROM payments
             WHERE accepted_at >= now() - make_interval(secs => ?)
               AND coalesce(finalised_at, accepted_at) < now() - make_interval(secs => ?)
             ORDER BY payment_id""";

    private static final String OVERDUE_ACTIONS = """
            SELECT payment_id FROM payments
             WHERE pending_action IS NOT NULL AND next_action_at < now() - make_interval(secs => ?)
             ORDER BY payment_id""";

    private static final String INCOMING_TRANSACTIONS = """
            SELECT debtor_agent_bic || ':' || tx_id FROM payments
             WHERE payment_id = ANY (?) AND direction = 'INCOMING' ORDER BY 1""";

    private static final String PENDING_TRANSMISSIONS = """
            SELECT tx_id FROM outgoing_transfers WHERE transmit_status = 'PENDING' ORDER BY tx_id""";

    private static final String OPEN_INCOMING = """
            SELECT debtor_agent_bic || ':' || tx_id FROM incoming_transfers
             WHERE answer_status IS NULL OR transmit_status = 'PENDING' ORDER BY 1""";

    private Populations() {}

    /**
     * The payments accepted within {@code lookback} and at least {@code quiescence} ago, and if final, final at least
     * that long: long enough for every asynchronous step (a memo released, a final event written, an answer sent) to
     * have happened.
     */
    public static List<UUID> settledWindow(Connection payments, Duration lookback, Duration quiescence)
            throws SQLException {
        try (var statement = payments.prepareStatement(SETTLED_WINDOW)) {
            statement.setDouble(1, seconds(lookback));
            statement.setDouble(2, seconds(quiescence));
            return uuids(statement);
        }
    }

    /**
     * The payments whose pending action is overdue by more than {@code tolerance} now, however young: INV-11 must not
     * wait for the quiescence of {@link #settledWindow} to see them.
     */
    public static List<UUID> overdueActions(Connection payments, Duration tolerance) throws SQLException {
        try (var statement = payments.prepareStatement(OVERDUE_ACTIONS)) {
            statement.setDouble(1, seconds(tolerance));
            return uuids(statement);
        }
    }

    /** The {@code debtorAgentBic:txId} of the incoming payments among {@code paymentIds} (ADR-010). */
    public static List<String> incomingTransactions(Connection payments, Collection<UUID> paymentIds)
            throws SQLException {
        try (var statement = payments.prepareStatement(INCOMING_TRANSACTIONS)) {
            statement.setArray(1, payments.createArrayOf("uuid", paymentIds.toArray()));
            return strings(statement);
        }
    }

    /** The {@code txId} of every outgoing transfer the gateway still has to transmit. */
    public static List<String> pendingTransmissions(Connection gateway) throws SQLException {
        try (var statement = gateway.prepareStatement(PENDING_TRANSMISSIONS)) {
            return strings(statement);
        }
    }

    /** The {@code debtorAgentBic:txId} of every incoming transfer not answered yet, or whose answer is not sent. */
    public static List<String> openIncoming(Connection gateway) throws SQLException {
        try (var statement = gateway.prepareStatement(OPEN_INCOMING)) {
            return strings(statement);
        }
    }

    static double seconds(Duration duration) {
        return duration.toMillis() / 1000.0;
    }

    private static List<UUID> uuids(PreparedStatement statement) throws SQLException {
        var ids = new ArrayList<UUID>();
        try (var rs = statement.executeQuery()) {
            while (rs.next()) {
                ids.add(rs.getObject(1, UUID.class));
            }
        }
        return ids;
    }

    private static List<String> strings(PreparedStatement statement) throws SQLException {
        var values = new ArrayList<String>();
        try (var rs = statement.executeQuery()) {
            while (rs.next()) {
                values.add(rs.getString(1));
            }
        }
        return values;
    }
}
