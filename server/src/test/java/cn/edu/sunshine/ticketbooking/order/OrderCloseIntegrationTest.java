package cn.edu.sunshine.ticketbooking.order;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import cn.edu.sunshine.ticketbooking.catalog.SessionQuotaCommands;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:mysql://127.0.0.1:3306/ticket_booking_test",
        "ticketing.close.scan-enabled=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("local")
@EnabledIfEnvironmentVariable(named = "TICKET_BOOKING_VERIFY_DB", matches = "true")
class OrderCloseIntegrationTest {
    private static final String API = "/api/v1";
    private static final Instant SALE = Instant.parse("2030-01-01T01:30:00Z");
    private static final Instant DEADLINE = SALE.plusSeconds(900);
    private static final String PASSWORD = "Integration-only-M13-Visitor-42";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcClient jdbc;
    @Autowired private SessionQuotaCommands quota;
    @Autowired private OrderCloseService closes;
    @MockitoBean private Clock clock;

    private String code;
    private String username;
    private long attractionId;
    private long sessionId;

    @BeforeEach
    void fixture() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase(Locale.ROOT);
        code = "QA-CLOSE-" + suffix;
        username = "qa" + suffix.toLowerCase(Locale.ROOT);
        jdbc.sql("INSERT INTO attractions (code, name) VALUES (:code, '关单独立测试景区')")
                .param("code", code).update();
        attractionId = jdbc.sql("SELECT id FROM attractions WHERE code = :code").param("code", code)
                .query(Long.class).single();
        when(clock.instant()).thenReturn(SALE.minusSeconds(3600));
        quota.create(new SessionQuotaCommands.NewSession(code, attractionId,
                LocalDateTime.of(2030, 1, 1, 10, 0), LocalDateTime.of(2030, 1, 1, 11, 0),
                LocalDateTime.of(2030, 1, 1, 9, 55), 6, "m13-test"));
        sessionId = jdbc.sql("SELECT id FROM visit_sessions WHERE code = :code").param("code", code)
                .query(Long.class).single();
        jdbc.sql("""
                INSERT INTO session_ticket_types (session_id, code, name, unit_price_fen, refund_rule)
                VALUES (:id, 'ADULT', '普通票', 8000, '测试条件'),
                       (:id, 'STUDENT', '学生票', 5000, '测试条件')
                """).param("id", sessionId).update();
        when(clock.instant()).thenReturn(SALE);
    }

    @AfterEach
    void cleanup() {
        if (sessionId != 0) {
            sql("DELETE FROM electronic_ticket_events WHERE ticket_id IN (SELECT t.id FROM electronic_tickets t JOIN ticket_orders o ON o.id=t.order_id WHERE o.session_id=:id)");
            sql("DELETE FROM electronic_tickets WHERE order_id IN (SELECT id FROM ticket_orders WHERE session_id=:id)");
            sql("DELETE FROM mock_payments WHERE order_id IN (SELECT id FROM ticket_orders WHERE session_id=:id)");
            sql("DELETE FROM session_quota_events WHERE session_id=:id");
            sql("DELETE FROM order_state_transitions WHERE order_id IN (SELECT id FROM ticket_orders WHERE session_id=:id)");
            sql("DELETE FROM ticket_orders WHERE session_id=:id");
            sql("DELETE FROM session_ticket_types WHERE session_id=:id");
            sql("DELETE FROM visit_sessions WHERE id=:id");
        }
        if (attractionId != 0) {
            jdbc.sql("DELETE FROM attractions WHERE id=:id").param("id", attractionId).update();
        }
        for (String name : List.of(username, username + "x")) {
            jdbc.sql("DELETE FROM account_sessions WHERE account_id IN (SELECT id FROM accounts WHERE username=:name)")
                    .param("name", name).update();
            jdbc.sql("DELETE FROM accounts WHERE username=:name").param("name", name).update();
        }
    }

    @Test
    void activeCancellationReleasesExactlyOnceAndPersistsReason() throws Exception {
        String token = register();
        String order = place(token, "book-one");
        balance(4, 2, 0);
        when(clock.instant()).thenReturn(SALE.plusSeconds(60));
        MvcResult first = cancel(token, order, "cancel-one");
        assertThat(first.getResponse().getStatus()).isEqualTo(200);
        JsonNode closed = body(first);
        assertThat(closed.path("status").asText()).isEqualTo("CLOSED");
        assertThat(closed.path("closeReason").asText()).isEqualTo("CANCELLED_BY_TOURIST");
        assertThat(closed.path("closedAt").asText()).isEqualTo("2030-01-01T09:31:00+08:00");
        assertThat(body(cancel(token, order, "cancel-one"))).isEqualTo(closed);
        assertThat(body(cancel(token, order, "new-cancel"))).isEqualTo(closed);
        assertThat(body(mvc.perform(get(API + "/orders/by-request/book-one")
                .header("Authorization", token)).andReturn())).isEqualTo(closed);
        balance(6, 0, 0);
        eventCount(order, 1);
        assertThat(body(pay(token, order, "pay-after-close")).path("code").asText()).isEqualTo("ORDER_NOT_PAYABLE");
    }

    @Test
    void deadlineBlocksPaymentBeforeCloseAndMissedScanReleasesOnRecovery() throws Exception {
        String token = register();
        String order = place(token, "book-expire");
        when(clock.instant()).thenReturn(DEADLINE);
        assertThat(body(pay(token, order, "late-payment")).path("code").asText()).isEqualTo("PAYMENT_EXPIRED");
        assertThat(body(mvc.perform(get(API + "/orders/" + order)
                .header("Authorization", token)).andReturn()).path("status").asText()).isEqualTo("PENDING_PAYMENT");
        balance(4, 2, 0);
        long id = jdbc.sql("SELECT id FROM ticket_orders WHERE order_no=:number").param("number", order)
                .query(Long.class).single();
        assertThat(closes.dueCandidates(100)).contains(id);
        new OrderCloseScanner(closes).scanOnce();
        assertThat(closes.expire(id)).isFalse();
        new OrderCloseScanner(closes).scanOnce();
        JsonNode closed = body(mvc.perform(get(API + "/orders/" + order)
                .header("Authorization", token)).andReturn());
        assertThat(closed.path("closeReason").asText()).isEqualTo("PAYMENT_TIMEOUT");
        assertThat(closed.path("closedAt").asText()).isEqualTo("2030-01-01T09:45:00+08:00");
        balance(6, 0, 0);
        eventCount(order, 1);
    }

    @Test
    void payAndCloseRaceCommitsOnlyOneOutcome() throws Exception {
        String token = register();
        String order = place(token, "book-race");
        when(clock.instant()).thenReturn(SALE.plusSeconds(30));
        var pool = Executors.newFixedThreadPool(2);
        var barrier = new CyclicBarrier(2);
        try {
            var payment = pool.submit(() -> { barrier.await(10, TimeUnit.SECONDS); return pay(token, order, "pay-race"); });
            var cancel = pool.submit(() -> { barrier.await(10, TimeUnit.SECONDS); return cancel(token, order, "cancel-race"); });
            int payStatus = payment.get(15, TimeUnit.SECONDS).getResponse().getStatus();
            int cancelStatus = cancel.get(15, TimeUnit.SECONDS).getResponse().getStatus();
            assertThat(List.of(payStatus, cancelStatus)).containsExactlyInAnyOrder(200, 409);
            if (payStatus == 200) {
                balance(4, 0, 2);
                eventCount(order, 0);
                assertThat(ticketCount(order)).isEqualTo(2);
            } else {
                balance(6, 0, 0);
                eventCount(order, 1);
                assertThat(ticketCount(order)).isZero();
            }
        } finally {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void rejectsOtherOwnerAndReusesOriginalOrderAfterLostResponse() throws Exception {
        String token = register();
        String order = place(token, "book-recovery");
        String other = register(username + "x");
        assertThat(cancel(other, order, "not-owner").getResponse().getStatus()).isEqualTo(404);
        String same = body(mvc.perform(post(API + "/orders").header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of(
                        "requestId", "book-recovery", "sessionCode", code,
                        "ticketTypeCode", "ADULT", "quantity", 2)))).andReturn()).path("orderNo").asText();
        assertThat(same).isEqualTo(order);
        assertThat(body(cancel(token, order, "bad!#$")).path("code").asText()).isEqualTo("INVALID_INPUT");
        balance(4, 2, 0);
    }

    private String register() throws Exception {
        return register(username);
    }

    private String register(String name) throws Exception {
        mvc.perform(post(API + "/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("username", name, "password", PASSWORD)))).andReturn();
        return "Bearer " + body(mvc.perform(post(API + "/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("username", name, "password", PASSWORD))))
                .andReturn()).path("token").asText();
    }

    private String place(String token, String request) throws Exception {
        MvcResult result = mvc.perform(post(API + "/orders").header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of(
                        "requestId", request, "sessionCode", code, "ticketTypeCode", "ADULT", "quantity", 2))))
                .andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(201);
        return body(result).path("orderNo").asText();
    }

    private MvcResult cancel(String token, String order, String request) throws Exception {
        return mvc.perform(post(API + "/orders/" + order + "/cancel").header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of("requestId", request))))
                .andReturn();
    }

    private MvcResult pay(String token, String order, String request) throws Exception {
        return mvc.perform(post(API + "/orders/" + order + "/mock-payment").header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("requestId", request, "amountFen", 16000))))
                .andReturn();
    }

    private JsonNode body(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    private void balance(int available, int reserved, int sold) {
        assertThat(jdbc.sql("SELECT available_count,reserved_count,sold_count FROM visit_sessions WHERE id=:id")
                .param("id", sessionId).query((r, i) -> List.of(r.getInt(1), r.getInt(2), r.getInt(3))).single())
                .containsExactly(available, reserved, sold);
    }

    private void eventCount(String order, int count) {
        assertThat(jdbc.sql("""
                SELECT COUNT(*) FROM session_quota_events e JOIN ticket_orders o ON o.id=e.order_id
                WHERE o.order_no=:number AND e.event_kind='ORDER_CLOSED'
                """).param("number", order).query(Long.class).single()).isEqualTo(count);
    }

    private long ticketCount(String order) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM electronic_tickets t JOIN ticket_orders o ON o.id=t.order_id
                WHERE o.order_no=:number
                """).param("number", order).query(Long.class).single();
    }

    private void sql(String statement) {
        jdbc.sql(statement).param("id", sessionId).update();
    }
}
