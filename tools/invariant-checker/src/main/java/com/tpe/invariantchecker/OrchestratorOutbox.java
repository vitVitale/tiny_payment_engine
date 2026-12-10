package com.tpe.invariantchecker;

import com.tpe.invariantchecker.EventInvariants.FinalEvent;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * The final events payment-orchestrator wrote to {@code payments.events}, from its outbox, for the production job's
 * INV-7 (specs/25-service-levels.md §6): what a test consumer reads from the topic in the system tests. The outbox
 * keeps a published row 7 days ({@code tpe.messaging.outbox.retention}), so {@code lookback} stays well below that.
 */
public final class OrchestratorOutbox {

    /** Through the outbox's published and unpublished indexes; the keys are matched afterwards. */
    private static final String FINAL_EVENTS = """
            SELECT message_key, message_type FROM outbox
             WHERE (published_at >= now() - make_interval(secs => ?) OR published_at IS NULL)
               AND topic = 'payments.events' AND message_type IN ('PaymentSettled', 'PaymentRejected')
             ORDER BY id""";

    private OrchestratorOutbox() {}

    /** The final events of {@code paymentIds} written within {@code lookback}, or not published yet. */
    public static List<FinalEvent> finalEvents(Connection payments, Collection<UUID> paymentIds, Duration lookback)
            throws SQLException {
        Set<String> keys = Set.copyOf(paymentIds.stream().map(UUID::toString).toList());
        var events = new ArrayList<FinalEvent>();
        try (var statement = payments.prepareStatement(FINAL_EVENTS)) {
            statement.setDouble(1, Populations.seconds(lookback));
            try (var rs = statement.executeQuery()) {
                while (rs.next()) {
                    String key = rs.getString("message_key");
                    if (keys.contains(key)) {
                        events.add(new FinalEvent(UUID.fromString(key), rs.getString("message_type")));
                    }
                }
            }
        }
        return events;
    }
}
