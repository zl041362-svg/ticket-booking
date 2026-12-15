package cn.edu.sunshine.ticketbooking.order;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import cn.edu.sunshine.ticketbooking.catalog.SessionQuotaCommands;
import cn.edu.sunshine.ticketbooking.catalog.SessionQuotaCommands.BookingSlot;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "ticketing.close.scan-enabled=false",
        "spring.datasource.url=jdbc:mysql://127.0.0.1:3306/ticket_booking_test",
        "TICKET_ADMIN_USERNAME=m12_it_admin",
        "TICKET_ADMIN_PASSWORD=Integration-only-M12-Admin-42"
})
@AutoConfigureMockMvc
@ActiveProfiles("local")
@EnabledIfEnvironmentVariable(named = "TICKET_BOOKING_VERIFY_DB", matches = "true")
class MockPaymentIntegrationTest {
    private static final String API = "/api/v1";
    private static final String VISITOR_PASSWORD = "Integration-only-M12-Visitor-42";
    private static final Instant SALE_TIME = Instant.parse("2030-01-01T01:30:00Z");
    private static final Instant PAY_TIME = SALE_TIME.plusSeconds(60);
    private static final LocalDateTime START = LocalDateTime.parse("2030-01-01T10:00:00");
    private static final int PRICE = 8000;

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcClient jdbc;
    @MockitoSpyBean private SessionQuotaCommands quota;
    @MockitoBean private Clock clock;

    private final List<String> buyers = new ArrayList<>();
    private long attractionId;
    private long sessionId;
    private String sessionCode;
    private String suffix;

    @BeforeEach
    void prepareFixture() {
        suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        sessionCode = ("QA-PAY-" + suffix).toUpperCase(Locale.ROOT);
        jdbc.sql("INSERT INTO attractions (code, name) VALUES (:code, '独立付款测试景区')")
                .param("code", sessionCode).update();
        attractionId = jdbc.sql("SELECT id FROM attractions WHERE code = :code").param("code", sessionCode)
                .query(Long.class).single();
        when(clock.instant()).thenReturn(SALE_TIME.minusSeconds(3600));
        quota.create(new SessionQuotaCommands.NewSession(sessionCode, attractionId, START, START.plusHours(1),
                START.minusMinutes(5), 6, "m12-test"));
        sessionId = jdbc.sql("SELECT id FROM visit_sessions WHERE code = :code").param("code", sessionCode)
                .query(Long.class).single();
        jdbc.sql("""
                INSERT INTO session_ticket_types (session_id, code, name, unit_price_fen, refund_rule)
                VALUES (:id, 'ADULT', '普通票', :price, '测试成交退票条件')
                """).param("id", sessionId).param("price", PRICE).update();
        when(clock.instant()).thenReturn(SALE_TIME);
    }

    @AfterEach
    void removeOwnFixture() {
        if (sessionId != 0) {
            execute("""
                    DELETE FROM electronic_ticket_events WHERE ticket_id IN (
                        SELECT t.id FROM electronic_tickets t JOIN ticket_orders o ON o.id = t.order_id
                        WHERE o.session_id = :id
                    )
                    """, sessionId);
            execute("DELETE FROM electronic_tickets WHERE order_id IN (SELECT id FROM ticket_orders WHERE session_id = :id)", sessionId);
            execute("DELETE FROM mock_payments WHERE order_id IN (SELECT id FROM ticket_orders WHERE session_id = :id)", sessionId);
            execute("DELETE FROM session_quota_events WHERE session_id = :id", sessionId);
            execute("DELETE FROM order_state_transitions WHERE order_id IN (SELECT id FROM ticket_orders WHERE session_id = :id)", sessionId);
            execute("DELETE FROM ticket_orders WHERE session_id = :id", sessionId);
            execute("DELETE FROM session_ticket_types WHERE session_id = :id", sessionId);
            execute("DELETE FROM visit_sessions WHERE id = :id", sessionId);
        }
        if (attractionId != 0) {
            execute("DELETE FROM attraction_closures WHERE attraction_id = :id", attractionId);
            execute("DELETE FROM attractions WHERE id = :id", attractionId);
        }
        for (String username : buyers) {
            jdbc.sql("DELETE FROM account_sessions WHERE account_id IN (SELECT id FROM accounts WHERE username = :name)")
                    .param("name", username).update();
            jdbc.sql("DELETE FROM accounts WHERE username = :name").param("name", username).update();
        }
    }

    @Test
    void paysSnapshottedFareAndIssuesTwoDistinctTicketsEvenAfterCatalogPriceChanges() throws Exception {
        String owner = buyer("owner");
        String order = place(owner, "book", 2).path("orderNo").asText();
        assertQuota(4, 2, 0);
        issuance(owner, order).andExpect(status().isOk()).andExpect(jsonPath("$.payment").doesNotExist())
                .andExpect(jsonPath("$.issuedTicketCount").value(0));
        jdbc.sql("UPDATE session_ticket_types SET unit_price_fen = 9000 WHERE session_id = :id AND code = 'ADULT'")
                .param("id", sessionId).update();
        when(clock.instant()).thenReturn(PAY_TIME);

        expectConflict(pay(owner, order, "pay", 18000), "AMOUNT_MISMATCH");
        assertQuota(4, 2, 0);
        assertPersisted(order, "PENDING_PAYMENT", 0);
        JsonNode result = success(pay(owner, order, "pay", 16000), order, 2);
        assertThat(result.path("payment").path("amountFen").asLong()).isEqualTo(16000);
        assertThat(result.path("payment").path("paidAt").asText()).isEqualTo("2030-01-01T09:31:00+08:00");
        JsonNode first = result.path("tickets").path(0);
        JsonNode second = result.path("tickets").path(1);
        assertThat(first.path("ticketCode").asText()).matches("ET-[A-F0-9]{32}");
        assertThat(second.path("ticketCode").asText()).matches("ET-[A-F0-9]{32}")
                .isNotEqualTo(first.path("ticketCode").asText());
        assertTicket(first, 1);
        assertTicket(second, 2);
        JsonNode retrieved = read(issuance(owner, order).andExpect(status().isOk()).andReturn());
        assertThat(retrieved.path("payment")).isEqualTo(result.path("payment"));
        assertThat(retrieved.path("tickets")).isEqualTo(result.path("tickets"));
        query(owner, "/orders/" + order).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PAID"))
                .andExpect(jsonPath("$.totalPriceFen").value(16000));
        assertQuota(4, 0, 2);
        assertPersisted(order, "PAID", 2);
        assertThat(jdbc.sql("""
                SELECT e.occurred_at_utc, e.reserved_count, e.sold_count FROM session_quota_events e
                JOIN ticket_orders o ON o.id = e.order_id
                WHERE o.order_no = :number AND e.session_id = o.session_id AND e.event_kind = 'ORDER_PAID'
                """).param("number", order).query((row, index) -> List.<Object>of(
                        row.getObject(1, LocalDateTime.class), row.getInt(2), row.getInt(3))).single())
                .containsExactly(LocalDateTime.ofInstant(PAY_TIME, ZoneOffset.UTC), 0, 2);
    }

    @Test
    void replaysSimultaneousRequestsAndRejectsChangesToAmountOrOrder() throws Exception {
        String owner = buyer("replay");
        String order = place(owner, "first-book", 2).path("orderNo").asText();
        String other = place(owner, "other-book", 1).path("orderNo").asText();
        when(clock.instant()).thenReturn(PAY_TIME);

        var executor = Executors.newFixedThreadPool(2);
        var start = new CyclicBarrier(2);
        JsonNode first;
        try {
            var left = executor.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return success(pay(owner, order, "same-payment", 16000), order, 2);
            });
            var right = executor.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return success(pay(owner, order, "same-payment", 16000), order, 2);
            });
            first = left.get(15, TimeUnit.SECONDS);
            assertThat(right.get(15, TimeUnit.SECONDS)).isEqualTo(first);
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }

        expectConflict(pay(owner, order, "same-payment", 16001), "REQUEST_CONFLICT");
        expectConflict(pay(owner, other, "same-payment", 16000), "REQUEST_CONFLICT");
        expectConflict(pay(owner, order, "new-payment", 16000), "ORDER_ALREADY_PAID");
        when(clock.instant()).thenReturn(SALE_TIME.plusSeconds(3600));
        JsonNode later = success(pay(owner, order, "same-payment", 16000), order, 2);
        // Replays keep the payment and tickets, but must not replay stale entry permission.
        JsonNode expected = first.deepCopy();
        for (JsonNode ticket : expected.path("tickets")) {
            assertThat(ticket.path("canRedeem").booleanValue()).isFalse();
            assertThat(ticket.path("redeemReason").asText()).isEqualTo("SESSION_NOT_STARTED");
            ((com.fasterxml.jackson.databind.node.ObjectNode) ticket).put("canRedeem", true)
                    .putNull("redeemReason").set("nextBoundaryAt", ticket.path("endsAt"));
        }
        assertThat(later).isEqualTo(expected);
        assertQuota(3, 1, 2);
        assertPersisted(order, "PAID", 2);
        assertPersisted(other, "PENDING_PAYMENT", 0);
    }

    @Test
    void restrictsPaymentToTheBuyerAndSharesIssuanceWithTheAdmin() throws Exception {
        String owner = buyer("buyer");
        String anotherBuyer = buyer("another");
        String admin = login("/admin/auth/login", "m12_it_admin", "Integration-only-M12-Admin-42");
        String order = place(owner, "book", 2).path("orderNo").asText();
        String adminQuery = "/admin/orders/" + order + "/issuance";
        mvc.perform(get(API + "/orders/{number}/issuance", order)).andExpect(status().isUnauthorized());
        query(owner, adminQuery).andExpect(status().isForbidden());
        query(admin, "/orders/" + order + "/issuance").andExpect(status().isForbidden());
        issuance(anotherBuyer, order).andExpect(status().isNotFound());
        pay(anotherBuyer, order, "wrong-buyer", 16000).andExpect(status().isNotFound());
        pay(admin, order, "wrong-role", 16000).andExpect(status().isForbidden());
        assertPersisted(order, "PENDING_PAYMENT", 0);

        when(clock.instant()).thenReturn(PAY_TIME);
        JsonNode result = success(pay(owner, order, "owner-pay", 16000), order, 2);
        JsonNode readable = read(query(admin, adminQuery).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.issuedTicketCount").value(2)).andReturn());
        assertThat(readable.path("payment")).isEqualTo(result.path("payment"));
        query(admin, "/admin/orders/" + order).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PAID"));
        issuance(anotherBuyer, order).andExpect(status().isNotFound());
        mvc.perform(post(API + "/auth/logout").header("Authorization", admin)).andExpect(status().isNoContent());
    }

    @ParameterizedTest
    @CsvSource({
            "2030-01-01T01:30:00Z, 2030-01-01T09:45:00+08:00",
            "2030-01-01T01:50:00Z, 2030-01-01T09:55:00+08:00"
    })
    void acceptsTheLastMicrosecondAndRejectsTheExactPaymentDeadline(String placedAt, String expectedDeadline) throws Exception {
        when(clock.instant()).thenReturn(Instant.parse(placedAt));
        String owner = buyer("limit");
        JsonNode early = place(owner, "earlier-book", 1);
        JsonNode edge = place(owner, "edge-book", 1);
        assertThat(early.path("payDeadlineAt").asText()).isEqualTo(expectedDeadline);
        assertThat(edge.path("payDeadlineAt").asText()).isEqualTo(expectedDeadline);

        Instant deadline = OffsetDateTime.parse(expectedDeadline).toInstant();
        when(clock.instant()).thenReturn(deadline.minus(1, ChronoUnit.MICROS));
        success(pay(owner, early.path("orderNo").asText(), "early-pay", PRICE), early.path("orderNo").asText(), 1);
        when(clock.instant()).thenReturn(deadline);
        String tooLate = edge.path("orderNo").asText();
        expectConflict(pay(owner, tooLate, "edge-pay", PRICE), "PAYMENT_EXPIRED");
        assertPersisted(tooLate, "PENDING_PAYMENT", 0);
        assertQuota(4, 1, 1);
    }

    @Test
    void rollsBackPaymentTicketsOrderAndQuotaAfterAWriteAndCanRetryTheSameRequest() throws Exception {
        String owner = buyer("rollback");
        String order = place(owner, "book", 2).path("orderNo").asText();
        when(clock.instant()).thenReturn(PAY_TIME);
        SessionQuotaCommands spyTarget = AopTestUtils.getUltimateTargetObject(quota);
        doAnswer(invocation -> {
            invocation.callRealMethod();
            assertQuota(4, 0, 2);
            assertPersisted(order, "PAID", 2);
            throw new TicketingException(HttpStatus.SERVICE_UNAVAILABLE, "TEST_WRITE_FAILURE", "模拟提交前失败");
        }).doCallRealMethod().when(spyTarget)
                .sellReservedForOrder(any(BookingSlot.class), anyLong(), anyLong(), anyInt(), any(Instant.class));

        pay(owner, order, "retry-after-rollback", 16000).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("TEST_WRITE_FAILURE"));
        assertQuota(4, 2, 0);
        assertPersisted(order, "PENDING_PAYMENT", 0);
        success(pay(owner, order, "retry-after-rollback", 16000), order, 2);
        assertQuota(4, 0, 2);
        assertPersisted(order, "PAID", 2);
    }

    @Autowired private org.springframework.transaction.PlatformTransactionManager transactionManager;

    @Test
    void paymentAndClosureSerializeInBothOrders() throws Exception {
        String owner = buyer("lock");
        String paid = place(owner, "before", 2).path("orderNo").asText();
        String waiting = place(owner, "after", 2).path("orderNo").asText();
        when(clock.instant()).thenReturn(PAY_TIME);
        var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        var executor = Executors.newSingleThreadExecutor();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        doAnswer(invocation -> {
            invocation.callRealMethod();
            entered.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when((SessionQuotaCommands) AopTestUtils.getUltimateTargetObject(quota))
                .sellReservedForOrder(any(BookingSlot.class), anyLong(), anyLong(), anyInt(), any(Instant.class));
        try {
            var first = executor.submit(() -> success(pay(owner, paid, "paid", 16000), paid, 2));
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            // A separate publication transaction cannot take the exclusive control lock mid-payment.
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> tx.executeWithoutResult(s ->
                    jdbc.sql("SELECT version FROM attraction_controls WHERE attraction_id=? FOR UPDATE NOWAIT")
                            .param(attractionId).query(Long.class).single()))
                    .hasRootCauseInstanceOf(java.sql.SQLException.class).hasStackTraceContaining("NOWAIT");
            release.countDown();
            first.get(10, TimeUnit.SECONDS);
            assertPersisted(paid, "PAID", 2);
            var attempted = new java.util.concurrent.CountDownLatch(1);
            var second = tx.execute(s -> {
                jdbc.sql("UPDATE attraction_controls SET version=version+1 WHERE attraction_id=?")
                        .param(attractionId).update();
                jdbc.sql("""
                        INSERT INTO attraction_closures(attraction_id,kind,starts_at,ends_at,published_at_utc,reason,notice,version)
                        VALUES(?,'TEMPORARY_CLOSURE',?,?,'2030-01-01 01:30:00','演练','演练',1)
                        """).params(attractionId, START, START.plusHours(1)).update();
                var pending = executor.submit(() -> {
                    attempted.countDown();
                    expectConflict(pay(owner, waiting, "blocked", 16000), "TEMPORARY_CLOSURE");
                    return true;
                });
                try {
                    assertThat(attempted.await(5, TimeUnit.SECONDS)).isTrue();
                    org.assertj.core.api.Assertions.assertThatThrownBy(() -> pending.get(200, TimeUnit.MILLISECONDS))
                            .isInstanceOf(java.util.concurrent.TimeoutException.class);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(ex);
                }
                return pending;
            });
            assertThat(second.get(10, TimeUnit.SECONDS)).isTrue();
            assertQuota(2, 2, 2);
            assertPersisted(waiting, "PENDING_PAYMENT", 0);
            assertPersisted(paid, "PAID", 2);
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    private String buyer(String role) throws Exception {
        String username = "pay" + suffix + role;
        buyers.add(username);
        mvc.perform(post(API + "/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("username", username, "password", VISITOR_PASSWORD))))
                .andExpect(status().isCreated());
        return login("/auth/login", username, VISITOR_PASSWORD);
    }

    private String login(String path, String username, String password) throws Exception {
        var result = mvc.perform(post(API + path).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", username, "password", password))))
                .andExpect(status().isOk()).andReturn();
        return "Bearer " + read(result).path("token").asText();
    }

    private JsonNode place(String token, String requestId, int quantity) throws Exception {
        var payload = Map.of("requestId", requestId, "sessionCode", sessionCode, "ticketTypeCode", "ADULT", "quantity", quantity);
        return read(mvc.perform(post(API + "/orders").header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(payload)))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("PENDING_PAYMENT")).andReturn());
    }

    private ResultActions pay(String token, String order, String requestId, long amountFen) throws Exception {
        return mvc.perform(post(API + "/orders/{number}/mock-payment", order).header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("requestId", requestId, "amountFen", amountFen))));
    }

    private ResultActions query(String token, String resource) throws Exception {
        return mvc.perform(get(API + resource).header("Authorization", token));
    }

    private ResultActions issuance(String token, String order) throws Exception {
        return query(token, "/orders/" + order + "/issuance");
    }

    private JsonNode success(ResultActions payment, String order, int issued) throws Exception {
        return read(payment.andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.orderNo").value(order)).andExpect(jsonPath("$.payment.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.payment.paymentNo").isNotEmpty()).andExpect(jsonPath("$.issuedTicketCount").value(issued))
                .andExpect(jsonPath("$.tickets.length()").value(issued)).andReturn());
    }

    private static void expectConflict(ResultActions result, String error) throws Exception {
        result.andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(error));
    }

    private JsonNode read(MvcResult response) throws Exception {
        return json.readTree(response.getResponse().getContentAsByteArray());
    }

    private static void assertTicket(JsonNode ticket, int ordinal) {
        assertThat(ticket.path("ordinal").asInt()).isEqualTo(ordinal);
        assertThat(ticket.path("status").asText()).isEqualTo("UNUSED");
        assertThat(ticket.path("attractionName").asText()).isEqualTo("独立付款测试景区");
        assertThat(ticket.path("startsAt").asText()).isEqualTo("2030-01-01T10:00:00+08:00");
        assertThat(ticket.path("endsAt").asText()).isEqualTo("2030-01-01T11:00:00+08:00");
    }

    private void assertQuota(int available, int reserved, int sold) {
        assertThat(jdbc.sql("SELECT available_count, reserved_count, sold_count FROM visit_sessions WHERE id = :id")
                .param("id", sessionId).query((row, index) -> List.of(row.getInt(1), row.getInt(2), row.getInt(3))).single())
                .containsExactly(available, reserved, sold);
    }

    private void assertPersisted(String orderNo, String orderStatus, int tickets) {
        long id = jdbc.sql("SELECT id FROM ticket_orders WHERE order_no = :number").param("number", orderNo)
                .query(Long.class).single();
        assertThat(jdbc.sql("SELECT status FROM ticket_orders WHERE id = :id").param("id", id)
                .query(String.class).single()).isEqualTo(orderStatus);
        int payments = "PAID".equals(orderStatus) ? 1 : 0;
        assertThat(count("SELECT COUNT(*) FROM mock_payments WHERE order_id = :id", id)).isEqualTo(payments);
        assertThat(count("SELECT COUNT(*) FROM electronic_tickets WHERE order_id = :id", id)).isEqualTo(tickets);
        assertThat(count("""
                SELECT COUNT(*) FROM electronic_ticket_events e JOIN electronic_tickets t ON t.id = e.ticket_id
                WHERE t.order_id = :id AND e.event_kind = 'ISSUED'
                """, id)).isEqualTo(tickets);
        assertThat(count("SELECT COUNT(*) FROM session_quota_events WHERE order_id = :id AND event_kind = 'ORDER_RESERVED'", id))
                .isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM session_quota_events WHERE order_id = :id AND event_kind = 'ORDER_PAID'", id))
                .isEqualTo(payments);
    }

    private long count(String sql, long id) {
        return jdbc.sql(sql).param("id", id).query(Long.class).single();
    }

    private void execute(String sql, long id) {
        jdbc.sql(sql).param("id", id).update();
    }
}
