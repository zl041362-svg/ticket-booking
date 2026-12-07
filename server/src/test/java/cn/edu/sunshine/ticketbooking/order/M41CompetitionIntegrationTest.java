package cn.edu.sunshine.ticketbooking.order;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import cn.edu.sunshine.ticketbooking.catalog.SessionQuotaCommands;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@SpringBootTest(properties = {
        "ticketing.close.scan-enabled=false", "ticketing.refund.scan-enabled=false",
        "ticketing.refund.injection=NONE",
        "TICKET_ADMIN_USERNAME=m41_it_admin", "TICKET_ADMIN_PASSWORD=Integration-only-M41-Admin-42"
})
@AutoConfigureMockMvc
@ActiveProfiles("local")
@EnabledIfEnvironmentVariable(named = "TICKET_M41_ROUNDS", matches = "1|20")
class M41CompetitionIntegrationTest {
    private static final Instant SALE = Instant.parse("2031-05-02T01:00:00Z");
    private static final Instant OPEN = Instant.parse("2031-05-02T02:00:00Z");
    private static final Instant DAY_END = Instant.parse("2031-05-02T16:00:00Z");
    private static final String PASSWORD = "Integration-only-M41-Visitor-42";
    private static final String ADMIN_PASSWORD = "Integration-only-M41-Admin-42";

    @Autowired private MockMvc mvc;
    @Autowired private JdbcClient jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private PlatformTransactionManager manager;
    @Autowired private SessionQuotaCommands quota;
    @Autowired private OrderCloseService closes;
    @Autowired private RefundRecoveryScanner refundScanner;
    @MockitoBean private Clock clock;

    private String suffix;
    private String batch;

    static IntStream rounds() {
        return IntStream.rangeClosed(1, Integer.parseInt(System.getenv("TICKET_M41_ROUNDS")));
    }

    @BeforeEach
    void prepare() {
        assertThat(jdbc.sql("SELECT DATABASE()").query(String.class).single()).matches("ticketm41[0-9a-f]{12}");
        suffix = UUID.randomUUID().toString().substring(0, 8);
        batch = System.getenv("TICKET_M41_BATCH");
        moveTo(SALE.minusSeconds(60));
    }

    @ParameterizedTest
    @MethodSource("rounds")
    void lastSeat(int round) throws Exception {
        Slot slot = slot("A", 1);
        String adult = tourist("a");
        String student = tourist("b");
        Facts before = facts(slot);
        assertThat(before.balance()).isEqualTo(new Balance(1, 1, 0, 0));
        assertThat(before.orders()).isEmpty();
        assertThat(before.quotaKinds()).containsExactly("CREATED");
        List<Action> actions = together(
                () -> action("ADULT", "a-" + suffix, SALE, () -> book(slot, adult, "a", "ADULT", 1)),
                () -> action("STUDENT", "b-" + suffix, SALE, () -> book(slot, student, "b", "STUDENT", 1)));
        Facts after = facts(slot);
        observe("LAST_SEAT", round, before, actions, after);
        assertThat(actions).extracting(Action::status).containsExactlyInAnyOrder(201, 409);
        Action winner = actions.stream().filter(a -> a.status() == 201).findFirst().orElseThrow();
        Action loser = actions.stream().filter(a -> a.status() == 409).findFirst().orElseThrow();
        assertThat(loser.code()).isEqualTo("QUOTA_INSUFFICIENT");
        assertThat(after.balance()).isEqualTo(new Balance(1, 0, 1, 0));
        assertThat(after.quotaKinds()).containsExactly("CREATED", "ORDER_RESERVED");
        assertThat(after.orders()).singleElement().satisfies(row -> {
            assertThat(row.get("order_no")).isEqualTo(winner.orderNo());
            assertThat(row.get("request_id")).isEqualTo(winner.requestId());
            assertThat(row.get("ticket_type_code")).isEqualTo(winner.action());
            assertThat(row.get("status")).isEqualTo("PENDING_PAYMENT");
        });
        assertThat(after.payments()).isEmpty();
        assertThat(after.tickets()).isEmpty();
        passed("LAST_SEAT", round);
    }

    @ParameterizedTest
    @MethodSource("rounds")
    void paymentAndExpiry(int round) throws Exception {
        Slot slot = slot("A", 6);
        String tourist = tourist("p");
        Call placed = expect(book(slot, tourist, "order", "ADULT", 2), 201);
        String order = placed.body().path("orderNo").asText();
        long id = orderId(order);
        Instant deadline = java.time.OffsetDateTime.parse(placed.body().path("payDeadlineAt").asText()).toInstant();
        Facts before = facts(slot);
        assertThat(before.balance()).isEqualTo(new Balance(6, 4, 2, 0));
        assertThat(before.orders()).singleElement().satisfies(row ->
                assertThat(row.get("status")).isEqualTo("PENDING_PAYMENT"));
        assertThat(before.quotaKinds()).containsExactly("CREATED", "ORDER_RESERVED");
        assertThat(before.payments()).isEmpty();
        assertThat(before.tickets()).isEmpty();

        // Before-deadline payment holds its real transaction open across the deadline.
        // Remaining rounds release both contenders together at or just after the deadline.
        Instant paymentTime = round <= 10 ? deadline.minusNanos(1000)
                : round <= 15 ? deadline : deadline.plusNanos(1000);
        List<Action> actions;
        if (paymentTime.isBefore(deadline)) {
            actions = paymentAcrossDeadline(tourist, order, id, paymentTime, deadline);
        } else {
            moveTo(paymentTime);
            actions = together(
                    () -> action("PAY", "pay-" + suffix, paymentTime, () -> pay(tourist, order)),
                    () -> action("EXPIRE", null, paymentTime, () -> expire(id, order, true)));
        }
        Facts after = facts(slot);
        observe("PAYMENT_EXPIRY", round, before, actions, after);
        Action payment = actions.get(0);
        Action expiry = actions.get(1);
        if (paymentTime.isBefore(deadline)) {
            assertThat(payment.status()).isEqualTo(200);
            assertThat(expiry.code()).isEqualTo("SCAN_NO_CHANGE");
            assertThat(after.orders().get(0).get("status")).isEqualTo("PAID");
            assertThat(after.payments()).singleElement().satisfies(row -> {
                assertThat(row.get("amount_fen")).isEqualTo(16000L);
                assertThat(row.get("paid_at_utc")).isEqualTo(LocalDateTime.ofInstant(paymentTime, ZoneOffset.UTC));
            });
            assertThat(after.tickets()).extracting(row -> row.get("status")).containsExactly("UNUSED", "UNUSED");
            assertThat(after.tickets()).extracting(row -> row.get("ticket_code")).doesNotHaveDuplicates();
            assertThat(after.ticketEvents()).extracting(row -> row.get("event_kind")).containsExactly("ISSUED", "ISSUED");
            assertThat(after.quotaKinds()).containsExactly("CREATED", "ORDER_RESERVED", "ORDER_PAID");
            assertThat(after.balance()).isEqualTo(new Balance(6, 4, 0, 2));
        } else {
            assertThat(payment.status()).isEqualTo(409);
            assertThat(payment.code()).isIn("PAYMENT_EXPIRED", "ORDER_NOT_PAYABLE");
            assertThat(expiry.code()).isEqualTo("SCAN_CLOSED");
            assertThat(after.orders().get(0).get("status")).isEqualTo("CLOSED");
            assertThat(after.orders().get(0).get("close_reason")).isEqualTo("PAYMENT_TIMEOUT");
            assertThat(after.payments()).isEmpty();
            assertThat(after.tickets()).isEmpty();
            assertThat(after.quotaKinds()).containsExactly("CREATED", "ORDER_RESERVED", "ORDER_CLOSED");
            assertThat(after.balance()).isEqualTo(new Balance(6, 6, 0, 0));
        }
        passed("PAYMENT_EXPIRY", round);
    }

    private List<Action> paymentAcrossDeadline(String tourist, String order, long id,
                                                Instant paymentTime, Instant deadline) throws Exception {
        moveTo(paymentTime);
        CountDownLatch written = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var payer = pool.submit(() -> action("PAY", "pay-" + suffix, paymentTime,
                    () -> transaction().execute(status -> {
                        Call response = expect(unchecked(() -> pay(tourist, order)), 200);
                        written.countDown();
                        await(release);
                        return response;
                    })));
            await(written);
            moveTo(deadline);
            var expirer = pool.submit(() -> action("EXPIRE", null, deadline, () -> expire(id, order, false)));
            waitForAccountLock();
            release.countDown();
            return List.of(payer.get(15, TimeUnit.SECONDS), expirer.get(15, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            stop(pool);
        }
    }

    private void waitForAccountLock() throws InterruptedException {
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            // PROCESSLIST shows this dedicated DB user its own connections, including the
            // expiry worker now waiting on the payer's account-row lock.
            long waiting = jdbc.sql("""
                    SELECT COUNT(*) FROM information_schema.PROCESSLIST
                    WHERE DB = DATABASE() AND ID <> CONNECTION_ID()
                      AND INFO LIKE 'SELECT id FROM accounts WHERE id = %FOR UPDATE'
                    """).query(Long.class).single();
            if (waiting == 1) {
                return;
            }
            Thread.sleep(10);
        } while (System.nanoTime() < limit);
        throw new AssertionError("Expiry worker did not reach the held account lock");
    }

    private Call expire(long id, String order, boolean expectCandidate) {
        boolean candidate = closes.dueCandidates(1000).contains(id);
        if (expectCandidate && !candidate) {
            // At/after the deadline a business rejection leaves the order pending.
            throw new AssertionError("Unpaid order missing from expiry candidates: " + order);
        }
        boolean closed = closes.expire(id);
        return new Call(null, json.valueToTree(Map.of("orderNo", order, "candidate", candidate,
                "code", closed ? "SCAN_CLOSED" : "SCAN_NO_CHANGE")));
    }

    @ParameterizedTest
    @MethodSource("rounds")
    void refundAndRedemption(int round) throws Exception {
        Slot slot = slot("A", 6);
        String tourist = tourist("r");
        String admin = admin();
        String checkerName = "m41c" + suffix;
        expect(send("/admin/checkers", admin, Map.of("requestId", "checker-" + suffix,
                "username", checkerName, "password", PASSWORD, "attractionCodes", List.of(slot.code()))), 201);
        String checker = login("/checker/auth/login", checkerName, PASSWORD);
        String order = expect(book(slot, tourist, "order", "ADULT", 2), 201).body().path("orderNo").asText();
        moveTo(SALE.plusSeconds(60));
        expect(pay(tourist, order), 200);
        moveTo(OPEN.minusSeconds(1800));
        String refund = expect(send("/orders/" + order + "/refund-applications", tourist,
                Map.of("requestId", "apply-" + suffix)), 201).body().path("refundNo").asText();
        Facts before = facts(slot);
        assertThat(before.orders().get(0).get("status")).isEqualTo("REFUND_REVIEWING");
        assertThat(before.refundRequests().get(0).get("status")).isEqualTo("PENDING_REVIEW");
        assertThat(before.tickets()).extracting(row -> row.get("status")).containsExactly("UNUSED", "UNUSED");
        assertThat(before.balance()).isEqualTo(new Balance(6, 4, 0, 2));
        assertThat(before.refunds()).isEmpty();
        assertThat(before.redemptions()).isEmpty();
        String ticket = (String) before.tickets().get(0).get("ticket_code");
        moveTo(OPEN);
        List<Action> actions = together(
                () -> action("APPROVE", "approve-" + suffix, OPEN, () -> {
                    Call accepted = send("/admin/refund-applications/" + refund + "/approval", admin,
                            Map.of("requestId", "approve-" + suffix));
                    if (accepted.status() == 202) {
                        refundScanner.scanOnce();
                    }
                    return accepted;
                }),
                () -> action("REDEEM", "redeem-" + suffix, OPEN,
                        () -> send("/checker/redemptions/confirm", checker,
                                Map.of("requestId", "redeem-" + suffix, "ticketCode", ticket))));
        Facts after = facts(slot);
        observe("REFUND_REDEMPTION", round, before, actions, after);
        assertThat(actions.get(0).status()).isEqualTo(202);
        assertThat(actions.get(1).status()).isEqualTo(409);
        assertThat(actions.get(1).code()).isIn("REFUND_FROZEN", "TICKET_VOIDED");
        assertThat(after.orders().get(0).get("status")).isEqualTo("REFUNDED");
        assertThat(after.refundRequests().get(0).get("status")).isEqualTo("SUCCEEDED");
        assertThat(after.tickets()).extracting(row -> row.get("status")).containsExactly("VOID", "VOID");
        assertThat(after.ticketEvents()).extracting(row -> row.get("event_kind"))
                .containsExactly("ISSUED", "ISSUED", "VOIDED", "VOIDED");
        assertThat(after.refunds()).singleElement().satisfies(row -> {
            assertThat(row.get("application_no")).isEqualTo(refund);
            assertThat((String) row.get("refund_no")).startsWith("RF-");
            assertThat(row.get("amount_fen")).isEqualTo(16000L);
            assertThat(row.get("ticket_count")).isEqualTo(2);
        });
        assertThat(after.payments()).isEqualTo(before.payments());
        assertThat(after.redemptions()).isEmpty();
        assertThat(after.quotaKinds()).containsExactly("CREATED", "ORDER_RESERVED", "ORDER_PAID", "ORDER_REFUNDED");
        assertThat(after.balance()).isEqualTo(new Balance(6, 6, 0, 0));
        passed("REFUND_REDEMPTION", round);
    }

    @Test
    void differentAttractionWriterMustResolveBeforeClose() throws Exception {
        Slot target = slot("A", 6);
        Slot other = slot("B", 6);
        String tourist = tourist("c");
        String targetOrder = expect(book(target, tourist, "target", "ADULT", 2), 201).body().path("orderNo").asText();
        String otherTourist = tourist("d");
        String otherOrder = expect(book(other, otherTourist, "other", "ADULT", 2), 201).body().path("orderNo").asText();
        moveTo(SALE.plusSeconds(30));
        expect(pay(tourist, targetOrder), 200);
        var targetScope = scope(target);
        var otherScope = scope(other);

        CountDownLatch written = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Call pending;
        Call provisional;
        String admin;
        var pool = Executors.newSingleThreadExecutor();
        try {
            var payment = pool.submit(() -> transaction().execute(status -> {
                Call response = expect(unchecked(() -> pay(otherTourist, otherOrder)), 200);
                written.countDown();
                await(release);
                return response;
            }));
            await(written);
            moveTo(DAY_END.plusSeconds(1));
            admin = admin();
            pending = expect(send("/admin/reports/close", admin, targetScope), 409);
            assertThat(pending.body().path("code").asText()).isEqualTo("REPORT_WRITERS_PENDING");
            assertThat(snapshotCount(target)).isZero();
            provisional = report(admin, "AS_OF", target);
            assertThat(provisional.body().path("closeStatus").asText()).isEqualTo("PROVISIONAL");
            assertThat(facts(other).payments()).isEmpty();
            release.countDown();
            assertThat(payment.get(15, TimeUnit.SECONDS).status()).isEqualTo(200);
        } finally {
            release.countDown();
            stop(pool);
        }
        Call closed = expect(send("/admin/reports/close", admin, targetScope), 200);
        Call repeat = expect(send("/admin/reports/close", admin, targetScope), 200);
        Call read = report(admin, "AS_OF", target);
        assertThat(snapshotCount(target)).isEqualTo(1);
        assertThat(repeat.body().path("recorded")).isEqualTo(closed.body().path("recorded"));
        assertThat(read.body().path("recorded")).isEqualTo(closed.body().path("recorded"));
        assertThat(read.body().path("historyDrift").asBoolean()).isFalse();

        Call targetTrade = report(admin, "TRADE", target);
        Call otherTrade = report(admin, "TRADE", other);
        Call otherClosed = expect(send("/admin/reports/close", admin, otherScope), 200);
        assertThat(snapshotCount(other)).isEqualTo(1);
        assertThat(closed.body().path("recorded").path("summary").path("paidFen").asLong()).isEqualTo(16000);
        assertThat(otherClosed.body().path("recorded").path("summary").path("paidFen").asLong()).isEqualTo(16000);
        assertTrade(targetTrade, targetOrder);
        assertTrade(otherTrade, otherOrder);
        assertThat(facts(other).payments()).hasSize(1);
        emit("M41 CROSS", Map.of("batch", batch, "target", target.code(), "other", other.code(),
                "whileOtherUncommitted", pending, "provisional", provisional, "confirmed", closed,
                "readBack", read, "trade", Map.of("target", targetTrade, "other", otherTrade),
                "otherConfirmed", otherClosed, "snapshotRows", Map.of(target.code(), 1, other.code(), 1)));
    }

    private Map<String, String> scope(Slot slot) {
        return Map.of("date", "2031-05-02", "attractionCode", slot.code(), "sessionCode", slot.code());
    }

    private void assertTrade(Call report, String orderNo) {
        assertThat(report.body().path("summary").path("paymentCount").asInt()).isEqualTo(1);
        assertThat(report.body().path("summary").path("netFen").asLong()).isEqualTo(16000);
        assertThat(report.body().path("details").findValues("orderNo").stream()
                .filter(JsonNode::isTextual).map(JsonNode::asText).toList()).containsOnly(orderNo);
        assertThat(report.body().path("details").findValuesAsText("kind").stream()
                .filter("PAYMENT"::equals).count()).isEqualTo(1);
    }

    private Call report(String admin, String mode, Slot slot) throws Exception {
        return expect(call(get("/api/v1/admin/reports").header("Authorization", admin)
                .param("mode", mode).param("date", "2031-05-02")
                .param("attractionCode", slot.code()).param("sessionCode", slot.code())), 200);
    }

    private long snapshotCount(Slot slot) {
        return jdbc.sql("SELECT COUNT(*) FROM report_closes WHERE session_scope = :id")
                .param("id", slot.id()).query(Long.class).single();
    }

    private Slot slot(String letter, int capacity) {
        String code = ("M41-" + letter + "-" + suffix).toUpperCase(java.util.Locale.ROOT);
        jdbc.sql("INSERT INTO attractions (code, name) VALUES (:code, 'M4.1独立测试景区')")
                .param("code", code).update();
        long attraction = jdbc.sql("SELECT id FROM attractions WHERE code = :code")
                .param("code", code).query(Long.class).single();
        LocalDateTime start = LocalDateTime.of(2031, 5, 2, 10, 0);
        quota.create(new SessionQuotaCommands.NewSession(code, attraction, start, start.plusHours(1),
                start.minusMinutes(5), capacity, "m41-test"));
        long id = jdbc.sql("SELECT id FROM visit_sessions WHERE code = :code")
                .param("code", code).query(Long.class).single();
        jdbc.sql("""
                INSERT INTO session_ticket_types (session_id, code, name, unit_price_fen, refund_rule)
                VALUES (:id, 'ADULT', '普通票', 8000, '场次开始前且整单未核销可退票'),
                       (:id, 'STUDENT', '学生票', 5000, '场次开始前且整单未核销可退票')
                """).param("id", id).update();
        moveTo(SALE);
        return new Slot(id, code);
    }

    private String tourist(String tag) throws Exception {
        String name = "m41" + suffix + tag;
        expect(send("/auth/register", null, Map.of("username", name, "password", PASSWORD)), 201);
        return login("/auth/login", name, PASSWORD);
    }

    private String admin() throws Exception {
        return login("/admin/auth/login", "m41_it_admin", ADMIN_PASSWORD);
    }

    private String login(String route, String name, String password) throws Exception {
        return "Bearer " + expect(send(route, null, Map.of("username", name, "password", password)), 200)
                .body().path("token").asText();
    }

    private Call book(Slot slot, String tourist, String tag, String type, int quantity) throws Exception {
        return send("/orders", tourist, Map.of("sessionCode", slot.code(), "ticketTypeCode", type,
                "requestId", tag + "-" + suffix, "quantity", quantity));
    }

    private Call pay(String tourist, String order) throws Exception {
        return send("/orders/" + order + "/mock-payment", tourist,
                Map.of("requestId", "pay-" + suffix, "amountFen", 16000));
    }

    private long orderId(String order) {
        return jdbc.sql("SELECT id FROM ticket_orders WHERE order_no = :order")
                .param("order", order).query(Long.class).single();
    }

    private Call send(String path, String token, Map<String, ?> body) throws Exception {
        var request = post("/api/v1" + path).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(body));
        if (token != null) {
            request.header("Authorization", token);
        }
        return call(request);
    }

    private Call call(MockHttpServletRequestBuilder request) throws Exception {
        var response = mvc.perform(request).andReturn().getResponse();
        return new Call(response.getStatus(), json.readTree(response.getContentAsByteArray()));
    }

    private Call expect(Call call, int status) {
        assertThat(call.status()).as("HTTP %s", call.body()).isEqualTo(status);
        return call;
    }

    private void moveTo(Instant time) {
        when(clock.instant()).thenReturn(time);
    }

    private TransactionTemplate transaction() {
        var tx = new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return tx;
    }

    private static void await(CountDownLatch latch) {
        unchecked(() -> {
            assertThat(latch.await(12, TimeUnit.SECONDS)).as("transaction coordination latch").isTrue();
            return true;
        });
    }

    private static <T> T unchecked(Callable<T> call) {
        try {
            return call.call();
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    private static List<Action> together(Callable<Action> first, Callable<Action> second) throws Exception {
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var left = pool.submit(() -> { barrier.await(10, TimeUnit.SECONDS); return first.call(); });
            var right = pool.submit(() -> { barrier.await(10, TimeUnit.SECONDS); return second.call(); });
            return List.of(left.get(15, TimeUnit.SECONDS), right.get(15, TimeUnit.SECONDS));
        } finally {
            stop(pool);
        }
    }

    private static void stop(java.util.concurrent.ExecutorService pool) throws InterruptedException {
        pool.shutdownNow();
        assertThat(pool.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
    }

    private Action action(String name, String request, Instant business, Callable<Call> call) throws Exception {
        Instant begin = Instant.now();
        Call response = call.call();
        return new Action(name, request, business, begin, Instant.now(), response.status(),
                response.body().path("code").asText(null), response.body().path("orderNo").asText(null),
                response.body());
    }

    private Facts facts(Slot slot) {
        var balance = jdbc.sql("""
                SELECT capacity, available_count, reserved_count, sold_count FROM visit_sessions WHERE id = :id
                """).param("id", slot.id()).query((row, index) ->
                new Balance(row.getInt(1), row.getInt(2), row.getInt(3), row.getInt(4))).single();
        assertThat(balance.available() + balance.reserved() + balance.sold()).isEqualTo(balance.capacity());
        return new Facts(slot.code(), balance,
                rows(slot, """
                        SELECT id, order_no, request_id, ticket_type_code, quantity, total_price_fen,
                               status, pay_deadline_at_utc, close_reason, closed_at_utc
                        FROM ticket_orders WHERE session_id = :id ORDER BY id
                        """),
                rows(slot, """
                        SELECT e.id, o.order_no, e.event_kind, e.occurred_at_utc, e.capacity,
                               e.reserved_count, e.sold_count, e.reason
                        FROM session_quota_events e LEFT JOIN ticket_orders o ON o.id = e.order_id
                        WHERE e.session_id = :id ORDER BY e.id
                        """),
                rows(slot, """
                        SELECT h.id, h.event_kind, h.from_status, h.to_status, h.occurred_at_utc
                        FROM order_state_transitions h JOIN ticket_orders o ON h.order_id = o.id
                        WHERE o.session_id = :id ORDER BY h.id
                        """),
                rows(slot, """
                        SELECT p.payment_no, p.request_id, p.amount_fen, p.paid_at_utc
                        FROM mock_payments p JOIN ticket_orders o ON p.order_id = o.id WHERE o.session_id = :id
                        """),
                rows(slot, """
                        SELECT t.ordinal, t.ticket_code, t.status, t.issued_at_utc
                        FROM electronic_tickets t JOIN ticket_orders o ON t.order_id = o.id
                        WHERE o.session_id = :id ORDER BY t.ordinal
                        """),
                rows(slot, """
                        SELECT e.id, t.ticket_code, e.event_kind, e.occurred_at_utc
                        FROM electronic_ticket_events e JOIN electronic_tickets t ON e.ticket_id = t.id
                        JOIN ticket_orders o ON t.order_id = o.id WHERE o.session_id = :id ORDER BY e.id
                        """),
                rows(slot, """
                        SELECT r.refund_no, r.status, r.processing_state, r.applied_at_utc, r.reviewed_at_utc
                        FROM refund_requests r JOIN ticket_orders o ON r.order_id = o.id WHERE o.session_id = :id
                        """),
                rows(slot, """
                        SELECT r.refund_no, a.refund_no AS application_no, r.amount_fen, r.ticket_count, r.refunded_at_utc
                        FROM refund_transactions r JOIN refund_requests a ON a.id = r.refund_request_id
                        JOIN ticket_orders o ON r.order_id = o.id WHERE o.session_id = :id
                        """),
                rows(slot, """
                        SELECT r.id FROM ticket_redemptions r JOIN electronic_tickets t ON r.ticket_id = t.id
                        JOIN ticket_orders o ON t.order_id = o.id WHERE o.session_id = :id
                        """));
    }

    private List<Map<String, Object>> rows(Slot slot, String sql) {
        return jdbc.sql(sql).param("id", slot.id()).query().listOfRows();
    }

    private void observe(String scenario, int round, Facts before, List<Action> actions, Facts after) throws Exception {
        emit("M41 ROUND", Map.of("batch", batch, "scenario", scenario, "round", round,
                "before", before, "actions", actions, "after", after));
        assertThat(actions.get(0).startedAt()).isBefore(actions.get(1).finishedAt());
        assertThat(actions.get(1).startedAt()).isBefore(actions.get(0).finishedAt());
    }

    private void passed(String scenario, int round) {
        System.out.printf("M41 PASS %s %d%n", scenario, round);
    }

    private void emit(String prefix, Object data) throws Exception {
        System.out.println(prefix + " " + json.writer().with(com.fasterxml.jackson.core.json.JsonWriteFeature.ESCAPE_NON_ASCII.mappedFeature()).writeValueAsString(data));
    }

    private record Slot(long id, String code) {}
    private record Call(Integer status, JsonNode body) {}
    private record Action(String action, String requestId, Instant businessTime, Instant startedAt, Instant finishedAt,
                          Integer status, String code, String orderNo, JsonNode response) {}
    private record Balance(int capacity, int available, int reserved, int sold) {}
    private record Facts(String sessionCode, Balance balance, List<Map<String, Object>> orders,
                         List<Map<String, Object>> quotaEvents, List<Map<String, Object>> transitions,
                         List<Map<String, Object>> payments, List<Map<String, Object>> tickets,
                         List<Map<String, Object>> ticketEvents, List<Map<String, Object>> refundRequests,
                         List<Map<String, Object>> refunds, List<Map<String, Object>> redemptions) {
        List<Object> quotaKinds() {
            return quotaEvents.stream().map(row -> row.get("event_kind")).toList();
        }
    }
}
