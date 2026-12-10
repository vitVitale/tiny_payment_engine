package com.tpe.invariantchecker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.tpe.iso20022model.CsmMessageType;
import com.tpe.iso20022model.EnvelopeCodec;
import com.tpe.iso20022model.Pacs002Builder;
import com.tpe.iso20022model.Pacs002Builder.Status;
import com.tpe.iso20022model.Pacs002Builder.StatusReport;
import com.tpe.paymentdomain.Bic;
import com.tpe.paymentdomain.EndToEndId;
import com.tpe.paymentdomain.MsgId;
import com.tpe.paymentdomain.ReasonCode;
import com.tpe.paymentdomain.TxId;
import com.tpe.paymentdomain.Uetr;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The production job's checks (specs/26-observability.md §12, 25 §6) as the job runs them: over the
 * {@link Populations} and the production evidence of {@link GatewayJournal} and {@link OrchestratorOutbox}, against
 * the schemas of the services' own migrations. Each check has a negative test seeded with exactly that violation
 * (20 §3). The databases are shared by the tests, and the ledger checks read all of them, so every assertion looks at
 * its own rows only.
 */
class ProductionChecksIT {

    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.6-alpine");
    private static final AtomicLong NUMBERS = new AtomicLong(7_000_000_000L);
    private static final String OUR_BIC = "TPEBDEFFXXX";
    private static final String PEER_BIC = "PEERDEFFXXX";
    private static final Duration SETTLED = Duration.ofHours(2);
    private static final Duration YOUNG = Duration.ofMinutes(10);
    private static final ProductionChecks.Settings SETTINGS = new ProductionChecks.Settings(Duration.ofDays(1),
            Duration.ofHours(1), Duration.ofSeconds(35), Duration.ofSeconds(3), Duration.ofSeconds(4),
            Duration.ofMillis(1_200));

    static {
        POSTGRES.start();
        try (var admin = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword()); var statement = admin.createStatement()) {
            statement.execute("CREATE DATABASE csm");
            statement.execute("CREATE DATABASE payments");
            statement.execute("CREATE DATABASE ledger");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        migrate("csm", "csm-gateway", Map.of());
        migrate("payments", "payment-orchestrator", Map.of());
        migrate("ledger", "ledger-service", Map.of("bankCode", "10010010"));
    }

    private final ProductionChecks.Databases databases = new ProductionChecks.Databases() {

        @Override
        public Connection payments() throws SQLException {
            return connection("payments");
        }

        @Override
        public Connection ledger() throws SQLException {
            return connection("ledger");
        }

        @Override
        public Connection gateway() throws SQLException {
            return connection("csm");
        }
    };

    private Connection gateway;
    private Connection payments;
    private Connection ledger;

    @BeforeEach
    void connect() throws SQLException {
        gateway = connection("csm");
        payments = connection("payments");
        ledger = connection("ledger");
    }

    @AfterEach
    void disconnect() throws SQLException {
        gateway.close();
        payments.close();
        ledger.close();
    }

    @Test
    void theScheduleIsThatOf25Section6() {
        assertThat(ProductionChecks.ALL).extracting(ProductionChecks.Check::name, ProductionChecks.Check::interval)
                .containsExactly(
                        tuple("INV-1", Duration.ofMinutes(5)), tuple("INV-2", Duration.ofMinutes(5)),
                        tuple("INV-12", Duration.ofMinutes(5)), tuple("INV-3", Duration.ofMinutes(5)),
                        tuple("INV-4", Duration.ofMinutes(5)), tuple("INV-11", Duration.ofMinutes(1)),
                        tuple("INV-7", Duration.ofHours(1)), tuple("INV-5", Duration.ofHours(1)),
                        tuple("INV-6", Duration.ofHours(1)));
    }

    // ---- INV-1, -2, -12: the whole ledger

    @Test
    void INV_1_anUnbalancedJournalEntryAnywhereInTheLedgerFails() throws SQLException {
        UUID entry = unbalancedEntry();

        assertThat(subjects(run("INV-1"), Set.of(entry.toString()))).containsExactly(entry.toString());
    }

    // ---- INV-3, -4: the settled window

    @Test
    void INV_3_aFinalPaymentPastTheQuiescenceWithAnActiveHoldFails() throws SQLException {
        UUID old = payment("OUTGOING", "REJECTED", SETTLED);
        UUID young = payment("OUTGOING", "REJECTED", YOUNG);
        UUID payer = customer();
        hold(old, payer, "ACTIVE");
        hold(young, payer, "ACTIVE");

        assertThat(subjects(run("INV-3"), ids(old, young))).containsExactly(old.toString());
    }

    @Test
    void INV_4_aFinalIncomingPaymentPastTheQuiescenceWithAnActivePendingCreditFails() throws SQLException {
        UUID old = payment("INCOMING", "REJECTED", SETTLED);
        UUID young = payment("INCOMING", "REJECTED", YOUNG);
        UUID payee = customer();
        pendingCredit(old, payee);
        pendingCredit(young, payee);

        assertThat(subjects(run("INV-4"), ids(old, young))).containsExactly(old.toString());
    }

    @Test
    void aPaymentFinalisedWithinTheQuiescenceIsNotCheckedYetHoweverOldItIs() throws SQLException {
        UUID late = payment("OUTGOING", "REJECTED", SETTLED);
        finalised(late, YOUNG);
        hold(late, customer(), "ACTIVE");

        assertThat(subjects(run("INV-3"), ids(late))).isEmpty();
    }

    @Test
    void aPaymentAcceptedBeforeTheLookbackIsNotChecked() throws SQLException {
        UUID ancient = payment("OUTGOING", "REJECTED", Duration.ofDays(2));
        hold(ancient, customer(), "ACTIVE");

        assertThat(subjects(run("INV-3"), ids(ancient))).isEmpty();
    }

    // ---- INV-11: the settled window, overdue actions however young, and the gateway's open rows

    @Test
    void INV_11_aYoungPaymentWithAnOverdueActionFailsWhileOneInFlightPasses() throws SQLException {
        UUID overdue = payment("OUTGOING", "FUNDS_RESERVED", YOUNG);
        pendingAction(overdue, Duration.ofMinutes(5));
        UUID inFlight = payment("OUTGOING", "FUNDS_RESERVED", YOUNG);
        pendingAction(inFlight, Duration.ofSeconds(-5));

        assertThat(subjects(run("INV-11"), ids(overdue, inFlight))).contains(overdue.toString())
                .doesNotContain(inFlight.toString());
    }

    @Test
    void INV_11_aPaymentPastTheQuiescenceThatIsNeitherFinalNorACaseFails() throws SQLException {
        UUID stuck = payment("OUTGOING", "SENT_TO_CSM", SETTLED);
        UUID young = payment("OUTGOING", "SENT_TO_CSM", YOUNG);

        assertThat(subjects(run("INV-11"), ids(stuck, young))).containsExactly(stuck.toString());
    }

    @Test
    void INV_11_aTransmissionPendingPastItsGiveUpWindowFails() throws SQLException {
        String stuck = transfer(Instant.now().minusSeconds(60), "PENDING");
        String due = transfer(Instant.now().plusSeconds(10), "PENDING");

        assertThat(subjects(run("INV-11"), Set.of(stuck, due))).containsExactly(stuck);
    }

    @Test
    void INV_11_anIncomingTransferUnansweredPastItsDeadlineFails() throws SQLException {
        String stuck = incomingTransfer(Instant.now().minusSeconds(60));
        String due = incomingTransfer(Instant.now().plusSeconds(5));

        assertThat(subjects(run("INV-11"), Set.of(stuck, due))).containsExactly(stuck);
    }

    // ---- INV-7: the orchestrator's outbox

    @Test
    void INV_7_aSecondFinalEventInTheOutboxFails() throws SQLException {
        UUID once = payment("OUTGOING", "SETTLED", SETTLED);
        finalEvent(once, "PaymentSettled");
        UUID twice = payment("OUTGOING", "SETTLED", SETTLED);
        finalEvent(twice, "PaymentSettled");
        finalEvent(twice, "PaymentSettled");

        assertThat(subjects(run("INV-7"), ids(once, twice))).containsExactly(twice.toString());
    }

    @Test
    void INV_7_aFinalPaymentWithoutItsEventFails() throws SQLException {
        UUID missing = payment("INCOMING", "REJECTED", SETTLED);
        UUID young = payment("INCOMING", "REJECTED", YOUNG);

        assertThat(subjects(run("INV-7"), ids(missing, young))).containsExactly(missing.toString());
    }

    // ---- INV-5: the gateway's deliveries

    @Test
    void INV_5_aPacs008DeliveredAfterItsSendByFails() throws SQLException {
        Instant sendBy = Instant.now().minusSeconds(30);
        String late = transfer(sendBy, "DELIVERED");
        delivered(late, sendBy.plusSeconds(2));
        String inTime = transfer(sendBy, "DELIVERED");
        delivered(inTime, sendBy.plusMillis(500));

        assertThat(subjects(run("INV-5"), Set.of(late, inTime))).containsExactly(late);
    }

    // ---- INV-6: the gateway's journal

    @Test
    void INV_6_twoAnswersJournalledForOneIncomingTransactionFail() throws SQLException {
        UUID answeredOnce = payment("INCOMING", "SETTLED", SETTLED);
        answer(answeredOnce, "ANSWER-A-" + NUMBERS.incrementAndGet(), Status.ACCEPTED);
        UUID answeredTwice = payment("INCOMING", "SETTLED", SETTLED);
        answer(answeredTwice, "ANSWER-B-" + NUMBERS.incrementAndGet(), Status.ACCEPTED);
        answer(answeredTwice, "ANSWER-C-" + NUMBERS.incrementAndGet(), Status.ACCEPTED);

        assertThat(subjects(run("INV-6"), ids(answeredOnce, answeredTwice)))
                .containsExactly(answeredTwice.toString());
    }

    @Test
    void INV_6_anAnswerTheGatewayGaveUpTransmittingIsNoAnswer() throws SQLException {
        UUID delivered = payment("INCOMING", "SETTLED", SETTLED);
        String deliveredAnswer = "ANSWER-F-" + NUMBERS.incrementAndGet();
        answer(delivered, deliveredAnswer, Status.ACCEPTED);
        answered(delivered, deliveredAnswer, "DELIVERED");
        UUID lost = payment("INCOMING", "SETTLED", SETTLED);
        String lostAnswer = "ANSWER-G-" + NUMBERS.incrementAndGet();
        answer(lost, lostAnswer, Status.ACCEPTED);
        answered(lost, lostAnswer, "GAVE_UP");

        assertThat(subjects(run("INV-6"), ids(delivered, lost))).containsExactly(lost.toString());
    }

    @Test
    void INV_6_aRejectingAnswerForASettledPaymentFails() throws SQLException {
        UUID settled = payment("INCOMING", "SETTLED", SETTLED);
        answer(settled, "ANSWER-D-" + NUMBERS.incrementAndGet(), Status.rejected(ReasonCode.AC04));

        assertThat(subjects(run("INV-6"), ids(settled))).containsExactly(settled.toString());
    }

    @Test
    void INV_6_anAnswerThatCannotBeReadFails() throws SQLException {
        UUID payment = payment("INCOMING", "SETTLED", SETTLED);
        journal(payment, "ANSWER-E-" + NUMBERS.incrementAndGet(), "<not-an-envelope/>");

        assertThat(run("INV-6")).filteredOn(v -> v.subject().equals(payment.toString()))
                .extracting(Violation::detail).singleElement().asString().contains(GatewayJournal.UNREADABLE);
    }

    // ---- running

    private List<Violation> run(String check) throws SQLException {
        return ProductionChecks.ALL.stream().filter(c -> c.name().equals(check)).findFirst().orElseThrow()
                .run(databases, SETTINGS);
    }

    private static List<String> subjects(List<Violation> violations, Set<String> mine) {
        return violations.stream().map(Violation::subject).filter(mine::contains).toList();
    }

    private static Set<String> ids(UUID... payments) {
        return Set.of(java.util.Arrays.stream(payments).map(UUID::toString).toArray(String[]::new));
    }

    // ---- databases

    private static void migrate(String database, String service, Map<String, String> placeholders) {
        Flyway.configure()
                .dataSource(url(database), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations(location("services/" + service + "/src/main/resources/db/migration"),
                        location("libs/messaging/src/main/resources/db/migration/messaging"))
                .placeholders(placeholders)
                .configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
                .load()
                .migrate();
    }

    private static String location(String path) {
        return "filesystem:" + Path.of("../../" + path).toAbsolutePath().normalize();
    }

    private static String url(String database) {
        return POSTGRES.getJdbcUrl().replaceFirst("/[^/?]+(\\?|$)", "/" + database + "$1");
    }

    private static Connection connection(String database) throws SQLException {
        return DriverManager.getConnection(url(database), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    // ---- orchestrator seeding

    private UUID payment(String direction, String state, Duration acceptedAgo) throws SQLException {
        UUID id = UUID.randomUUID();
        boolean incoming = direction.equals("INCOMING");
        try (var statement = payments.prepareStatement("""
                INSERT INTO payments (payment_id, direction, state, on_us, tx_id, uetr, end_to_end_id, msg_id,
                  amount_minor, currency, debtor_name, debtor_iban, debtor_agent_bic, creditor_name, creditor_iban,
                  creditor_agent_bic, accepted_at, answer_deadline, finalised_at, created_at, updated_at)
                VALUES (?, ?, ?, false, ?, ?, 'E2E', ?, 100, 'EUR', 'Payer', 'DE00PAYER', ?, 'Payee', 'DE00PAYEE', ?,
                  now() - make_interval(secs => ?), CASE WHEN ? THEN now() END,
                  CASE WHEN ? THEN now() - make_interval(secs => ?) END, now(), now())""")) {
            statement.setObject(1, id);
            statement.setString(2, direction);
            statement.setString(3, state);
            statement.setString(4, "TX" + NUMBERS.incrementAndGet());
            statement.setObject(5, UUID.randomUUID());
            statement.setString(6, incoming ? "MSG" + NUMBERS.incrementAndGet() : null);
            statement.setString(7, incoming ? PEER_BIC : OUR_BIC);
            statement.setString(8, incoming ? OUR_BIC : PEER_BIC);
            statement.setDouble(9, acceptedAgo.toSeconds());
            statement.setBoolean(10, incoming);
            statement.setBoolean(11, state.equals("SETTLED") || state.equals("REJECTED"));
            statement.setDouble(12, acceptedAgo.toSeconds());
            statement.executeUpdate();
        }
        return id;
    }

    /** {@code SEND} due {@code ago} in the past; a negative {@code ago} is in the future. */
    private void pendingAction(UUID payment, Duration ago) throws SQLException {
        try (var statement = payments.prepareStatement("""
                UPDATE payments SET pending_action = 'SEND', next_action_at = now() - make_interval(secs => ?)
                 WHERE payment_id = ?""")) {
            statement.setDouble(1, ago.toSeconds());
            statement.setObject(2, payment);
            statement.executeUpdate();
        }
    }

    private void finalised(UUID payment, Duration ago) throws SQLException {
        try (var statement = payments.prepareStatement(
                "UPDATE payments SET finalised_at = now() - make_interval(secs => ?) WHERE payment_id = ?")) {
            statement.setDouble(1, ago.toSeconds());
            statement.setObject(2, payment);
            statement.executeUpdate();
        }
    }

    private void finalEvent(UUID payment, String type) throws SQLException {
        try (var statement = payments.prepareStatement("""
                INSERT INTO outbox (event_id, topic, message_key, message_type, schema_version, payload, published_at)
                VALUES (?, 'payments.events', ?, ?, 1, '{}'::jsonb, now())""")) {
            statement.setObject(1, UUID.randomUUID());
            statement.setString(2, payment.toString());
            statement.setString(3, type);
            statement.executeUpdate();
        }
    }

    private String txIdOf(UUID payment) throws SQLException {
        try (var statement = payments.prepareStatement("SELECT tx_id FROM payments WHERE payment_id = ?")) {
            statement.setObject(1, payment);
            try (var rs = statement.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }

    // ---- ledger seeding

    private UUID customer() throws SQLException {
        UUID id = UUID.randomUUID();
        try (var statement = ledger.prepareStatement("""
                INSERT INTO accounts (account_id, iban, kind, customer_id, status, booked_minor, held_minor, opened_at)
                VALUES (?, ?, 'CUSTOMER', ?, 'OPEN', 0, 0, now())""")) {
            statement.setObject(1, id);
            statement.setString(2, "DE00" + "10010010" + NUMBERS.incrementAndGet());
            statement.setString(3, "CUST-" + id);
            statement.executeUpdate();
        }
        return id;
    }

    /** The hold of {@code payment}: its id is the payment's, as the orchestrator creates it. */
    private void hold(UUID payment, UUID account, String status) throws SQLException {
        try (var statement = ledger.prepareStatement("""
                INSERT INTO holds (hold_id, account_id, amount_minor, status, payment_id, created_at)
                VALUES (?, ?, 100, ?, ?, now())""")) {
            statement.setObject(1, payment);
            statement.setObject(2, account);
            statement.setString(3, status);
            statement.setObject(4, payment);
            statement.executeUpdate();
        }
    }

    /** An {@code ACTIVE} pending credit of an incoming {@code payment}: its id is the payment's (ADR-010). */
    private void pendingCredit(UUID payment, UUID account) throws SQLException {
        try (var statement = ledger.prepareStatement("""
                INSERT INTO pending_credits (pending_credit_id, debtor_agent_bic, tx_id, account_id, amount_minor,
                  status, payment_id, created_at)
                VALUES (?, ?, ?, ?, 100, 'ACTIVE', ?, now())""")) {
            statement.setObject(1, payment);
            statement.setString(2, PEER_BIC);
            statement.setString(3, "TX" + NUMBERS.incrementAndGet());
            statement.setObject(4, account);
            statement.setObject(5, payment);
            statement.executeUpdate();
        }
    }

    /** A journal entry with a single posting: it cannot balance (INV-1); the ledger's own trigger is off for it. */
    private UUID unbalancedEntry() throws SQLException {
        UUID id = UUID.randomUUID();
        UUID account = customer();
        ledger.setAutoCommit(false);
        try (var replica = ledger.createStatement()) {
            replica.execute("SET LOCAL session_replication_role = replica");
        }
        try (var entry = ledger.prepareStatement("""
                INSERT INTO journal_entries (entry_id, entry_type, payment_id, created_at)
                VALUES (?, 'PAYMENT_OUT', ?, now())""");
                var posting = ledger.prepareStatement("""
                        INSERT INTO postings (entry_id, account_id, side, amount_minor, created_at)
                        VALUES (?, ?, 'DR', 100, now())""")) {
            entry.setObject(1, id);
            entry.setObject(2, UUID.randomUUID());
            entry.executeUpdate();
            posting.setObject(1, id);
            posting.setObject(2, account);
            posting.executeUpdate();
            ledger.commit();
        } catch (SQLException e) {
            ledger.rollback();
            throw e;
        } finally {
            ledger.setAutoCommit(true);
        }
        return id;
    }

    // ---- gateway seeding

    private String transfer(Instant sendBy, String transmitStatus) throws SQLException {
        String txId = "TX" + NUMBERS.incrementAndGet();
        try (var statement = gateway.prepareStatement("""
                INSERT INTO outgoing_transfers (tx_id, payment_id, uetr, msg_id, accepted_at, send_by, deadline_at,
                  send_status, journalled_at, transmit_status)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'SENT', now(), ?)""")) {
            statement.setString(1, txId);
            statement.setObject(2, UUID.randomUUID());
            statement.setObject(3, UUID.randomUUID());
            statement.setString(4, "MSG" + txId);
            statement.setTimestamp(5, Timestamp.from(sendBy.minusSeconds(10)));
            statement.setTimestamp(6, Timestamp.from(sendBy));
            statement.setTimestamp(7, Timestamp.from(sendBy.plusSeconds(10)));
            statement.setString(8, transmitStatus);
            statement.executeUpdate();
        }
        return txId;
    }

    private void delivered(String txId, Instant at) throws SQLException {
        try (var statement = gateway.prepareStatement(
                "UPDATE outgoing_transfers SET delivered_at = ? WHERE tx_id = ?")) {
            statement.setTimestamp(1, Timestamp.from(at));
            statement.setString(2, txId);
            statement.executeUpdate();
        }
    }

    /** An incoming transfer not answered yet, as {@code <debtorAgentBic>:<txId>}. */
    private String incomingTransfer(Instant answerDeadline) throws SQLException {
        String txId = "TX" + NUMBERS.incrementAndGet();
        try (var statement = gateway.prepareStatement("""
                INSERT INTO incoming_transfers (debtor_agent_bic, tx_id, msg_id, received_at, answer_deadline)
                VALUES (?, ?, ?, ?, ?)""")) {
            statement.setString(1, PEER_BIC);
            statement.setString(2, txId);
            statement.setString(3, "MSG" + txId);
            statement.setTimestamp(4, Timestamp.from(answerDeadline.minusSeconds(2)));
            statement.setTimestamp(5, Timestamp.from(answerDeadline));
            statement.executeUpdate();
        }
        return PEER_BIC + ":" + txId;
    }

    /** The gateway's transfer of the incoming {@code payment}, answered with {@code answerMsgId}. */
    private void answered(UUID payment, String answerMsgId, String transmitStatus) throws SQLException {
        String txId = txIdOf(payment);
        try (var statement = gateway.prepareStatement("""
                INSERT INTO incoming_transfers (debtor_agent_bic, tx_id, msg_id, received_at, answer_deadline,
                  answer_status, answer_decided_by, answered_at, answer_msg_id, transmit_status)
                VALUES (?, ?, ?, now() - interval '2 hours', now() - interval '2 hours', 'ACCP', 'VERDICT',
                  now() - interval '2 hours', ?, ?)""")) {
            statement.setString(1, PEER_BIC);
            statement.setString(2, txId);
            statement.setString(3, "MSG" + txId);
            statement.setString(4, answerMsgId);
            statement.setString(5, transmitStatus);
            statement.executeUpdate();
        }
    }

    /** The answer {@code pacs.002} to the incoming {@code payment}, as the gateway journals it (15 §6.3). */
    private void answer(UUID payment, String msgId, Status status) throws SQLException {
        String txId = txIdOf(payment);
        String xml = new EnvelopeCodec().join(new Pacs002Builder().build(new StatusReport(new MsgId(msgId),
                Instant.now(), new MsgId("MSG" + txId), CsmMessageType.PACS_008, new TxId(txId),
                new EndToEndId("E2E"), new Uetr(UUID.randomUUID().toString()), new Bic(PEER_BIC), status,
                new Bic(OUR_BIC), new Bic("CSMXDEFFXXX"))));
        journal(payment, msgId, xml);
    }

    private void journal(UUID payment, String msgId, String xml) throws SQLException {
        try (var statement = gateway.prepareStatement("""
                INSERT INTO message_journal (direction, message_type, msg_id, tx_id, debtor_agent_bic, xml, valid, at)
                VALUES ('OUT', 'pacs.002.001.10', ?, ?, ?, ?, true, now())""")) {
            statement.setString(1, msgId);
            statement.setString(2, txIdOf(payment));
            statement.setString(3, PEER_BIC);
            statement.setString(4, xml);
            statement.executeUpdate();
        }
    }
}
