package com.tpe.invariantchecker;

import com.tpe.invariantchecker.CsmInvariants.Answer;
import com.tpe.invariantchecker.CsmInvariants.SimulatorMessage;
import com.tpe.iso20022model.EnvelopeCodec;
import com.tpe.iso20022model.pacs002v10.Document;
import com.tpe.iso20022model.pacs002v10.StatusReason6Choice;
import com.tpe.iso20022model.pacs002v10.StatusReasonInformation12;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * What reached the CSM, from csm-gateway's own records (specs/15-csm-gateway.md §5), for the production job: there
 * is no simulator log there (specs/25-service-levels.md §6, INV-5 and INV-6 "from the gateway journal"). The results
 * are the inputs {@link CsmInvariants} takes from the simulator in the system tests.
 */
public final class GatewayJournal {

    /** An answer whose envelope cannot be read: it agrees with no payment, so INV-6 reports it. */
    public static final String UNREADABLE = "UNREADABLE";

    private static final String DELIVERED = """
            SELECT tx_id, delivered_at FROM outgoing_transfers
             WHERE delivered_at >= now() - make_interval(secs => ?) ORDER BY tx_id""";

    /**
     * By {@code tx_id} for the journal's index; the debtor agent is matched afterwards. The gateway journals an answer
     * once, when it decides it, and transmits it afterwards (15 §6.3): the transfer's answer counts only once it is
     * {@code DELIVERED}. A journalled answer that is not the transfer's (a second decision) counts as sent: INV-6
     * reports it.
     */
    private static final String ANSWERS = """
            SELECT j.msg_id, j.tx_id, j.debtor_agent_bic, j.xml FROM message_journal j
              LEFT JOIN incoming_transfers t ON t.answer_msg_id = j.msg_id
             WHERE j.direction = 'OUT' AND j.message_type LIKE 'pacs.002%' AND j.tx_id = ANY (?)
               AND (t.answer_msg_id IS NULL OR t.transmit_status = 'DELIVERED')
             ORDER BY j.id""";

    private static final EnvelopeCodec ENVELOPES = new EnvelopeCodec();

    private GatewayJournal() {}

    /**
     * Every {@code pacs.008} the CSM accepted within {@code lookback}, at the time the gateway recorded its delivery,
     * as {@link CsmInvariants#noTransmissionAfterSendBy} takes the simulator's received log.
     */
    public static List<SimulatorMessage> deliveredTransmissions(Connection gateway, Duration lookback)
            throws SQLException {
        var messages = new ArrayList<SimulatorMessage>();
        try (var statement = gateway.prepareStatement(DELIVERED)) {
            statement.setDouble(1, Populations.seconds(lookback));
            try (var rs = statement.executeQuery()) {
                while (rs.next()) {
                    messages.add(new SimulatorMessage(rs.getString("tx_id"), "RECEIVED", "pacs.008",
                            rs.getTimestamp("delivered_at").toInstant()));
                }
            }
        }
        return messages;
    }

    /**
     * Every answer {@code pacs.002} the gateway delivered to the CSM for these {@code debtorAgentBic:txId}
     * transactions, as {@link CsmInvariants#oneAnswerPerIncoming} takes the simulator's received log.
     */
    public static List<Answer> answers(Connection gateway, Collection<String> transactions) throws SQLException {
        Set<String> wanted = Set.copyOf(transactions);
        Object[] txIds = transactions.stream().map(t -> t.substring(t.indexOf(':') + 1)).distinct().toArray();
        var answers = new ArrayList<Answer>();
        try (var statement = gateway.prepareStatement(ANSWERS)) {
            statement.setArray(1, gateway.createArrayOf("varchar", txIds));
            try (var rs = statement.executeQuery()) {
                while (rs.next()) {
                    String bic = rs.getString("debtor_agent_bic");
                    String txId = rs.getString("tx_id");
                    if (bic != null && wanted.contains(bic + ":" + txId)) {
                        answers.add(answer(bic, txId, rs.getString("msg_id"), rs.getString("xml")));
                    }
                }
            }
        }
        return answers;
    }

    private static Answer answer(String bic, String txId, String msgId, String xml) {
        if (!(ENVELOPES.split(xml) instanceof EnvelopeCodec.Accepted(var envelope))
                || !(envelope.document() instanceof Document document)) {
            return new Answer(bic, txId, msgId, UNREADABLE, null);
        }
        var transaction = document.getFIToFIPmtStsRpt().getTxInfAndSts().getFirst();
        String reason = transaction.getStsRsnInf().stream().findFirst()
                .map(StatusReasonInformation12::getRsn).map(StatusReason6Choice::getCd).orElse(null);
        return new Answer(bic, txId, msgId, transaction.getTxSts(), reason);
    }
}
