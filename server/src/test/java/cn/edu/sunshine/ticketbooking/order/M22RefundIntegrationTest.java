package cn.edu.sunshine.ticketbooking.order;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:mysql://127.0.0.1:3306/ticket_booking_test",
        "ticketing.close.scan-enabled=false",
        "ticketing.refund.scan-enabled=false",
        "ticketing.refund.injection=NONE",
        "TICKET_ADMIN_USERNAME=m22_it_admin",
        "TICKET_ADMIN_PASSWORD=Integration-only-M22-Admin-42"
})
@AutoConfigureMockMvc
@ActiveProfiles("local")
@EnabledIfEnvironmentVariable(named = "TICKET_BOOKING_VERIFY_DB", matches = "true")
class M22RefundIntegrationTest {
    private static final String API = "/api/v1";
    private static final Instant NOW = Instant.parse("2031-03-01T01:00:00Z");
    private static final String ADMIN_PASSWORD = "Integration-only-M22-Admin-42";
    private static final String TOURIST_PASSWORD = "Integration-only-M22-Tourist-42";
    private static final String CHECKER_PASSWORD = "Integration-only-M22-Checker-42";
    private static final String RULE_WITH_PERIOD = "场次开始前且整单未核销，可申请整单退票。";
    private static final String RULE_WITHOUT_PERIOD = "场次开始前且整单未核销，可申请整单退票";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcClient jdbc;
    @Autowired private SessionQuotaCommands quota;
    @Autowired private RefundRecoveryScanner scanner;
    @Autowired private RefundExecutionService executionService;
    @Autowired private RefundInjection injection;
    @MockitoBean private Clock clock;

    private String suffix;
    private String attractionCode;
    private String sessionCode;
    private long sessionId;
    private long attractionId;
    private final List<String> accounts = new ArrayList<>();
    private Instant cursor;
    private String lastUsername;

    @BeforeEach
    void prepare() {
        suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase(Locale.ROOT);
        attractionCode = "M22A-" + suffix;
        sessionCode = "M22S-" + suffix;
        cursor = NOW;
        when(clock.instant()).thenReturn(cursor);
        jdbc.sql("""
                INSERT INTO attractions (code, name, region, description, opening_hours, notice, refund_rule)
                VALUES (:code, 'M2.2 独立测试景区', '测试省退票市', '整单退票测试', '08:00-18:00',
                        '整单退票测试公告', :rule)
                """).param("code", attractionCode).param("rule", RULE_WITH_PERIOD).update();
        attractionId = jdbc.sql("SELECT id FROM attractions WHERE code = :code")
                .param("code", attractionCode).query(Long.class).single();
        when(clock.instant()).thenReturn(cursor.minusSeconds(3600));
        quota.create(new SessionQuotaCommands.NewSession(sessionCode, attractionId,
                LocalDateTime.of(2031, 4, 1, 9, 0), LocalDateTime.of(2031, 4, 1, 10, 0),
                LocalDateTime.of(2031, 4, 1, 8, 55), 6, "m22-fixture"));
        sessionId = jdbc.sql("SELECT id FROM visit_sessions WHERE code = :code")
                .param("code", sessionCode).query(Long.class).single();
        jdbc.sql("""
                INSERT INTO session_ticket_types (session_id, code, name, unit_price_fen, refund_rule)
                VALUES (:id, 'ADULT', '普通票', 8000, :rule)
                """).param("id", sessionId).param("rule", RULE_WITHOUT_PERIOD).update();
        when(clock.instant()).thenReturn(cursor);
        injection.resetForTest();
    }

    @AfterEach
    void cleanUp() {
        if (suffix == null) {
            return;
        }
        String prefix = "m22-" + suffix.toLowerCase(Locale.ROOT);
        jdbc.sql("""
                DELETE FROM refund_transactions WHERE order_id IN
                    (SELECT id FROM ticket_orders WHERE session_id = :id)
                """).param("id", sessionId).update();
        jdbc.sql("""
                DELETE FROM refund_requests WHERE order_id IN
                    (SELECT id FROM ticket_orders WHERE session_id = :id)
                """).param("id", sessionId).update();
        jdbc.sql("""
                DELETE FROM electronic_ticket_events WHERE ticket_id IN (
                    SELECT t.id FROM electronic_tickets t JOIN ticket_orders o ON o.id = t.order_id
                    WHERE o.session_id = :id)
                """).param("id", sessionId).update();
        jdbc.sql("""
                DELETE FROM electronic_tickets WHERE order_id IN
                    (SELECT id FROM ticket_orders WHERE session_id = :id)
                """).param("id", sessionId).update();
        jdbc.sql("""
                DELETE FROM mock_payments WHERE order_id IN
                    (SELECT id FROM ticket_orders WHERE session_id = :id)
                """).param("id", sessionId).update();
        jdbc.sql("DELETE FROM session_quota_events WHERE session_id = :id").param("id", sessionId).update();
        jdbc.sql("""
                DELETE FROM order_state_transitions WHERE order_id IN
                    (SELECT id FROM ticket_orders WHERE session_id = :id)
                """).param("id", sessionId).update();
        jdbc.sql("DELETE FROM ticket_orders WHERE session_id = :id").param("id", sessionId).update();
        jdbc.sql("DELETE FROM session_ticket_types WHERE session_id = :id").param("id", sessionId).update();
        jdbc.sql("DELETE FROM visit_sessions WHERE id = :id").param("id", sessionId).update();
        jdbc.sql("""
                DELETE FROM attraction_checker_grants WHERE attraction_id = :id
                """).param("id", attractionId).update();
        jdbc.sql("DELETE FROM operation_logs WHERE request_id LIKE :prefix")
                .param("prefix", prefix + "%").update();
        for (String username : accounts) {
            jdbc.sql("""
                    DELETE FROM attraction_checker_grants WHERE account_id IN
                        (SELECT id FROM accounts WHERE username = :name)
                    """).param("name", username).update();
            jdbc.sql("DELETE FROM account_sessions WHERE account_id IN (SELECT id FROM accounts WHERE username = :name)")
                    .param("name", username).update();
            jdbc.sql("DELETE FROM accounts WHERE username = :name").param("name", username).update();
        }
        jdbc.sql("DELETE FROM attractions WHERE code = :code").param("code", attractionCode).update();
    }

    // ---------- 1. 申请成功：审核中、冻结、已售不变 ----------

    @Test
    void appliesForReviewAndFreezesWithoutTouchingSold() throws Exception {
        String token = visitor("apply");
        String orderNo = paidOrder(token, "apply");
        String refundNo = apply(token, orderNo, "m22-" + suffix.toLowerCase(Locale.ROOT) + "-apply-1",
                "  行程变更，整单未使用  ");

        JsonNode application = read(mvc.perform(get(API + "/refund-applications/by-request/{requestId}",
                        "m22-" + suffix.toLowerCase(Locale.ROOT) + "-apply-1").header("Authorization", token))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn());
        assertThat(application.path("refundNo").asText()).isEqualTo(refundNo);
        assertThat(application.path("status").asText()).isEqualTo("PENDING_REVIEW");
        assertThat(application.path("orderStatus").asText()).isEqualTo("REFUND_REVIEWING");
        assertThat(application.path("applyReason").asText()).isEqualTo("行程变更，整单未使用");
        assertThat(application.path("policy").path("code").asText()).isEqualTo("FULL_REFUND_BEFORE_START");
        assertThat(orderStatus(orderNo)).isEqualTo("REFUND_REVIEWING");
        assertThat(sold()).isEqualTo(2);
        assertThat(available()).isEqualTo(4);
        assertThat(ticketStatuses(orderNo)).containsExactly("UNUSED", "UNUSED");
        assertThat(count("SELECT COUNT(*) FROM refund_requests r JOIN ticket_orders o ON o.id = r.order_id"
                + " WHERE o.order_no = :no", orderNo)).isEqualTo(1);
        assertThat(read(mvc.perform(get(API + "/orders/{no}", orderNo).header("Authorization", token))
                .andReturn()).path("useState").asText()).isEqualTo("REFUND_FROZEN");
    }

    // ---------- 2. 延迟审核：改价、改策略后仍按成交快照与申请时刻 ----------

    @Test
    void delayedReviewUsesOrderSnapshotAndApplyTime() throws Exception {
        String token = visitor("delayed");
        String admin = admin();
        String orderNo = paidOrder(token, "delayed");
        apply(token, orderNo, requestId("delayed-apply"), "申请时价格 8000");

        String priceRequest = requestId("delayed-price");
        mvc.perform(put(API + "/admin/sessions/{code}/ticket-types/{type}", sessionCode, "ADULT")
                        .header("Authorization", admin).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", priceRequest, "name", "普通票",
                                "unitPriceFen", 9500, "refundRule", RULE_WITH_PERIOD))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
        mvc.perform(put(API + "/admin/sessions/{code}/ticket-types/{type}/refund-policy", sessionCode, "ADULT")
                        .header("Authorization", admin).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", requestId("delayed-policy"),
                                "code", "NO_REFUND"))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());

        String refundNo = refundNoOf(orderNo);
        moveTo(Instant.parse("2031-04-01T01:05:00Z"));
        admin = admin();
        JsonNode approval = approve(admin, refundNo, requestId("delayed-approve"));
        assertThat(approval.path("orderStatus").asText()).isEqualTo("REFUNDING");
        scanner.scanOnce();

        JsonNode detail = read(mvc.perform(get(API + "/admin/refund-applications/{no}", refundNo)
                .header("Authorization", admin)).andReturn());
        assertThat(detail.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(detail.path("orderStatus").asText()).isEqualTo("REFUNDED");
        assertThat(detail.path("refund").path("amountFen").asLong()).isEqualTo(16000);
        assertThat(detail.path("refundPolicy").path("code").asText()).isEqualTo("FULL_REFUND_BEFORE_START");
        assertThat(detail.path("refundRuleText").asText()).isEqualTo(RULE_WITHOUT_PERIOD);
        assertThat(OffsetDateTime.parse(detail.path("session").path("startsAt").asText()).toInstant())
                .isEqualTo(Instant.parse("2031-04-01T01:00:00Z"));
        assertThat(OffsetDateTime.parse(detail.path("review").path("reviewedAt").asText()).toInstant())
                .isAfter(Instant.parse("2031-04-01T01:00:00Z"));
        assertThat(sold()).isZero();
        assertThat(available()).isEqualTo(6);
    }

    // ---------- 3. 开始当刻拒绝 ----------

    @Test
    void rejectsApplicationAtSessionStartInstant() throws Exception {
        String token = visitor("start");
        String orderNo = paidOrder(token, "start");
        moveTo(Instant.parse("2031-04-01T01:00:00Z"));
        String fresh = login("/auth/login", lastUsername, TOURIST_PASSWORD);
        mvc.perform(post(API + "/orders/{no}/refund-applications", orderNo).header("Authorization", fresh)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", requestId("start-at")))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code")
                        .value("SESSION_STARTED"));
        assertThat(orderStatus(orderNo)).isEqualTo("PAID");
        assertThat(count("SELECT COUNT(*) FROM refund_requests r JOIN ticket_orders o ON o.id = r.order_id"
                + " WHERE o.order_no = :no", orderNo)).isZero();

        moveTo(Instant.parse("2031-04-01T00:59:59Z"));
        apply(fresh, orderNo, requestId("start-before"), "开始前一秒");
        assertThat(orderStatus(orderNo)).isEqualTo("REFUND_REVIEWING");
    }

    // ---------- 4. 含已用票拒绝 ----------

    @Test
    void rejectsApplicationWhenAnyTicketIsUsed() throws Exception {
        String token = visitor("used");
        String orderNo = paidOrder(token, "used");
        Long ticketId = jdbc.sql("""
                SELECT t.id FROM electronic_tickets t JOIN ticket_orders o ON o.id = t.order_id
                WHERE o.order_no = :no ORDER BY t.ordinal LIMIT 1
                """).param("no", orderNo).query(Long.class).single();
        jdbc.sql("UPDATE electronic_tickets SET status = 'USED' WHERE id = :id")
                .param("id", ticketId).update();
        mvc.perform(post(API + "/orders/{no}/refund-applications", orderNo).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", requestId("used-apply")))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code")
                        .value("TICKET_ALREADY_USED"));
        assertThat(orderStatus(orderNo)).isEqualTo("PAID");
        assertThat(sold()).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM refund_requests r JOIN ticket_orders o ON o.id = r.order_id"
                + " WHERE o.order_no = :no", orderNo)).isZero();
    }

    // ---------- 5. 游客跨单读写 ----------

    @Test
    void hidesOtherTouristsOrdersAndApplications() throws Exception {
        String owner = visitor("owner");
        String other = visitor("other");
        String orderNo = paidOrder(owner, "owner");
        String applyRequest = requestId("owner-apply");
        String refundNo = apply(owner, orderNo, applyRequest, "本人申请");
        String anotherOrder = paidOrder(owner, "owner2");

        assertThat(status(post(API + "/orders/{no}/refund-applications", orderNo)
                .header("Authorization", other).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("requestId", requestId("other-apply"))))))
                .isEqualTo(404);
        assertThat(status(get(API + "/orders/{no}/refund", orderNo).header("Authorization", other))).isEqualTo(404);
        assertThat(status(get(API + "/refund-applications/by-request/{id}", applyRequest)
                .header("Authorization", other))).isEqualTo(404);
        assertThat(status(get(API + "/admin/refund-applications/{no}", refundNo)
                .header("Authorization", other))).isEqualTo(403);
        assertThat(status(post(API + "/orders/{no}/refund-applications", anotherOrder)
                .header("Authorization", owner).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("requestId", applyRequest)))))
                .isEqualTo(409);
    }

    // ---------- 6. 其他角色 403 ----------

    @Test
    void enforcesRolesOnRefundEndpoints() throws Exception {
        String admin = admin();
        String token = visitor("roles");
        String orderNo = paidOrder(token, "roles");
        String checker = checker("roles");
        String refundNo = apply(token, orderNo, requestId("roles-apply"), "角色校验");

        assertThat(status(get(API + "/admin/refund-applications").header("Authorization", checker))).isEqualTo(403);
        assertThat(status(get(API + "/admin/refund-applications/{no}", refundNo)
                .header("Authorization", checker))).isEqualTo(403);
        assertThat(status(post(API + "/orders/{no}/refund-applications", orderNo)
                .header("Authorization", admin).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("requestId", requestId("admin-apply"))))))
                .isEqualTo(403);
        assertThat(status(post(API + "/orders/{no}/refund-applications", orderNo)
                .header("Authorization", checker).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("requestId", requestId("checker-apply"))))))
                .isEqualTo(403);
        assertThat(status(get(API + "/admin/refund-tasks").header("Authorization", token))).isEqualTo(403);
    }

    // ---------- 7. 双态冻结、sold 不变 ----------

    @Test
    void keepsSoldUnchangedWhileReviewingAndRefunding() throws Exception {
        String token = visitor("frozen");
        String admin = admin();
        String orderNo = paidOrder(token, "frozen");
        String refundNo = apply(token, orderNo, requestId("frozen-apply"), "冻结校验");
        assertThat(orderStatus(orderNo)).isEqualTo("REFUND_REVIEWING");
        assertThat(sold()).isEqualTo(2);
        assertThat(ticketStatuses(orderNo)).containsExactly("UNUSED", "UNUSED");
        assertThat(read(mvc.perform(get(API + "/orders/{no}", orderNo).header("Authorization", token))
                .andReturn()).path("useState").asText()).isEqualTo("REFUND_FROZEN");
        JsonNode detail = read(mvc.perform(get(API + "/admin/refund-applications/{no}", refundNo)
                .header("Authorization", admin)).andReturn());
        JsonNode publicSession = read(mvc.perform(get(API + "/sessions/{code}", sessionCode)).andReturn());
        assertThat(detail.path("session").path("startsAt").asText())
                .isEqualTo(publicSession.path("startsAt").asText());
        assertThat(detail.path("session").path("endsAt").asText())
                .isEqualTo(publicSession.path("endsAt").asText());
        assertThat(detail.path("session").path("salesCutoffAt").asText())
                .isEqualTo(publicSession.path("salesCutoffAt").asText());
        mvc.perform(post(API + "/orders/{no}/cancel", orderNo).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", requestId("frozen-cancel")))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code")
                        .value("ORDER_NOT_PAYABLE"));

        approve(admin, refundNo, requestId("frozen-approve"));
        assertThat(orderStatus(orderNo)).isEqualTo("REFUNDING");
        assertThat(sold()).isEqualTo(2);
        assertThat(available()).isEqualTo(4);
        assertThat(ticketStatuses(orderNo)).containsExactly("UNUSED", "UNUSED");
        mvc.perform(post(API + "/orders/{no}/cancel", orderNo).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", requestId("frozen-cancel-2")))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code")
                        .value("ORDER_NOT_PAYABLE"));
        JsonNode tasks = read(mvc.perform(get(API + "/admin/refund-tasks").param("state", "REFUNDING")
                .header("Authorization", admin)).andReturn());
        boolean found = false;
        for (JsonNode item : tasks.path("items")) {
            if (refundNo.equals(item.path("refundNo").asText())) {
                found = true;
                assertThat(item.path("processing").path("resumable").asBoolean()).isTrue();
            }
        }
        assertThat(found).isTrue();
        assertThat(sold()).isEqualTo(2);
    }

    // ---------- 8. 原请求回查与改内容冲突 ----------

    @Test
    void replaysApplicationAndRejectsChangedContent() throws Exception {
        String token = visitor("replay");
        String orderNo = paidOrder(token, "replay");
        String request = requestId("replay-apply");
        String first = apply(token, orderNo, request, "行程变更");
        MvcResult replay = mvc.perform(post(API + "/orders/{no}/refund-applications", orderNo)
                        .header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", request,
                                "reason", "  行程变更 "))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn();
        assertThat(read(replay).path("refundNo").asText()).isEqualTo(first);
        assertThat(read(replay).path("replayed").asBoolean()).isTrue();
        assertThat(count("SELECT COUNT(*) FROM refund_requests r JOIN ticket_orders o ON o.id = r.order_id"
                + " WHERE o.order_no = :no", orderNo)).isEqualTo(1);

        assertThat(status(post(API + "/orders/{no}/refund-applications", orderNo)
                .header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("requestId", request, "reason", "行程变更（改）")))))
                .isEqualTo(409);
        String secondOrder = paidOrder(token, "replay2");
        assertThat(status(post(API + "/orders/{no}/refund-applications", secondOrder)
                .header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("requestId", request, "reason", "行程变更")))))
                .isEqualTo(409);
    }

    // ---------- 9. 服务复制/重试只产生一笔退款 ----------

    @Test
    void executesRefundExactlyOnceUnderRetryAndReplay() throws Exception {
        String token = visitor("once");
        String admin = admin();
        String orderNo = paidOrder(token, "once");
        String refundNo = apply(token, orderNo, requestId("once-apply"), "只退一次");
        String approveRequest = requestId("once-approve");
        approve(admin, refundNo, approveRequest);
        scanner.scanOnce();
        assertThat(orderStatus(orderNo)).isEqualTo("REFUNDED");

        JsonNode replay = approve(admin, refundNo, approveRequest);
        assertThat(replay.path("replayed").asBoolean()).isTrue();
        Long applicationId = jdbc.sql("SELECT id FROM refund_requests WHERE refund_no = :no")
                .param("no", refundNo).query(Long.class).single();
        executionService.execute(applicationId);
        scanner.scanOnce();

        assertThat(count("SELECT COUNT(*) FROM refund_transactions WHERE order_id ="
                + " (SELECT id FROM ticket_orders WHERE order_no = :no)", orderNo)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM session_quota_events WHERE session_id = :id"
                + " AND event_kind = 'ORDER_REFUNDED'", null)).isEqualTo(1);
        assertThat(sold()).isZero();
        assertThat(available()).isEqualTo(6);
        assertThat(ticketStatuses(orderNo)).containsExactly("VOID", "VOID");
        assertThat(count("SELECT COUNT(*) FROM electronic_ticket_events e"
                + " JOIN electronic_tickets t ON t.id = e.ticket_id JOIN ticket_orders o ON o.id = t.order_id"
                + " WHERE o.order_no = :no AND e.event_kind = 'VOIDED'", orderNo)).isEqualTo(2);
    }

    @Test
    void publicCalendarRestocksLastPaidTicketOnlyAfterRefundAndAllowsResale() throws Exception {
        String token = visitor("resale");
        String admin = admin();
        paidOrder(token, "first-five", 5);
        assertPublicStock(1);
        String last = paidOrder(token, "last", 1);
        assertThat(sold()).isEqualTo(6);
        assertPublicStock(0);
        String refund = apply(token, last, requestId("last-apply"), "退回最后一张");
        approve(admin, refund, requestId("last-approve"));
        assertPublicStock(0);
        scanner.scanOnce();
        assertThat(orderStatus(last)).isEqualTo("REFUNDED");
        assertThat(ticketStatuses(last)).containsExactly("VOID");
        assertPublicStock(1);
        String resale = paidOrder(token, "resale", 1);
        assertThat(resale).isNotEqualTo(last);
        assertThat(sold()).isEqualTo(6);
        assertPublicStock(0);
    }

    private void assertPublicStock(int expected) throws Exception {
        assertThat(available()).isEqualTo(expected);
        JsonNode items = read(mvc.perform(get(API + "/attractions/availability")
                .param("date", "2031-04-01").param("keyword", "M2.2 独立测试景区"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn()).path("items");
        JsonNode item = java.util.stream.StreamSupport.stream(items.spliterator(), false)
                .filter(row -> attractionCode.equals(row.path("code").asText())).findFirst().orElseThrow();
        JsonNode day = read(mvc.perform(get(API + "/attractions/{code}/calendar", attractionCode)
                .param("month", "2031-04"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn()).path("days").path(0);
        for (var row : List.of(item, day, day.path("sessions").path(0))) {
            assertThat(row.path("available").asInt(-1)).isEqualTo(expected);
            assertThat(row.path("status").asText()).isEqualTo(expected == 0 ? "SOLD_OUT" : "AVAILABLE");
            if (expected == 0) assertThat(row.path("minPriceFen").isNull()).isTrue();
            else assertThat(row.path("minPriceFen").asInt()).isEqualTo(8000);
        }
    }

    // ---------- 10. 写入中途抛异常，整单原子回滚 ----------

    @Test
    void rollsBackWholeExecutionWhenInjectedMidway() throws Exception {
        String token = visitor("rollback");
        String admin = admin();
        String orderNo = paidOrder(token, "rollback");
        String refundNo = apply(token, orderNo, requestId("rollback-apply"), "回滚校验");
        approve(admin, refundNo, requestId("rollback-approve"));

        injection.setModeForTest(RefundInjection.Mode.ROLLBACK_AFTER_TICKETS);
        scanner.scanOnce();
        assertThat(orderStatus(orderNo)).isEqualTo("REFUNDING");
        assertThat(ticketStatuses(orderNo)).containsExactly("UNUSED", "UNUSED");
        assertThat(sold()).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM refund_transactions WHERE order_id ="
                + " (SELECT id FROM ticket_orders WHERE order_no = :no)", orderNo)).isZero();
        assertThat(quotaEventCount("ORDER_REFUNDED", orderNo)).isZero();

        scanner.scanOnce();
        assertThat(orderStatus(orderNo)).isEqualTo("REFUNDED");
        assertThat(sold()).isZero();
        assertThat(quotaEventCount("ORDER_REFUNDED", orderNo)).isEqualTo(1);

        String secondOrder = paidOrder(token, "rollback2");
        String secondRefund = apply(token, secondOrder, requestId("rollback2-apply"), "回补后回滚");
        approve(admin, secondRefund, requestId("rollback2-approve"));
        injection.setModeForTest(RefundInjection.Mode.ROLLBACK_AFTER_QUOTA);
        scanner.scanOnce();
        assertThat(orderStatus(secondOrder)).isEqualTo("REFUNDING");
        assertThat(sold()).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM refund_transactions WHERE order_id ="
                + " (SELECT id FROM ticket_orders WHERE order_no = :no)", secondOrder)).isZero();
        assertThat(quotaEventCount("ORDER_REFUNDED", secondOrder)).isZero();
        scanner.scanOnce();
        assertThat(orderStatus(secondOrder)).isEqualTo("REFUNDED");
    }

    // ---------- 11. 渠道模拟失败 → 终态 FAILED + 订单回 PAID ----------

    @Test
    void failsPermanentlyWhenChannelInjectionIsOn() throws Exception {
        String token = visitor("channel");
        String admin = admin();
        String orderNo = paidOrder(token, "channel");
        String refundNo = apply(token, orderNo, requestId("channel-apply"), "渠道失败");
        approve(admin, refundNo, requestId("channel-approve"));
        injection.setModeForTest(RefundInjection.Mode.CHANNEL_FAIL);
        scanner.scanOnce();

        assertThat(orderStatus(orderNo)).isEqualTo("PAID");
        JsonNode detail = read(mvc.perform(get(API + "/admin/refund-applications/{no}", refundNo)
                .header("Authorization", admin)).andReturn());
        assertThat(detail.path("status").asText()).isEqualTo("FAILED");
        assertThat(detail.path("processing").path("lastErrorCode").asText()).isEqualTo("REFUND_FAILED");
        assertThat(ticketStatuses(orderNo)).containsExactly("UNUSED", "UNUSED");
        assertThat(sold()).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM refund_transactions WHERE order_id ="
                + " (SELECT id FROM ticket_orders WHERE order_no = :no)", orderNo)).isZero();

        injection.resetForTest();
        String secondApplication = apply(token, orderNo, requestId("channel-apply-2"), "失败后再申请");
        assertThat(secondApplication).isNotBlank();
        assertThat(orderStatus(orderNo)).isEqualTo("REFUND_REVIEWING");
        JsonNode application = read(mvc.perform(get(API + "/refund-applications/by-request/{id}",
                        requestId("channel-apply-2")).header("Authorization", token)).andReturn());
        assertThat(application.path("attemptNo").asInt()).isEqualTo(2);
    }

    // ---------- 12. 驳回后再申请 ----------

    @Test
    void allowsReapplyAfterRejection() throws Exception {
        String token = visitor("reject");
        String admin = admin();
        String orderNo = paidOrder(token, "reject");
        String refundNo = apply(token, orderNo, requestId("reject-apply"), "待驳回");
        JsonNode rejection = read(mvc.perform(post(API + "/admin/refund-applications/{no}/rejection", refundNo)
                        .header("Authorization", admin).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", requestId("reject-do"),
                                "reason", "含已核销票，不符合整单退票条件"))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn());
        assertThat(rejection.path("status").asText()).isEqualTo("REJECTED");
        assertThat(rejection.path("orderStatus").asText()).isEqualTo("PAID");
        assertThat(orderStatus(orderNo)).isEqualTo("PAID");
        assertThat(sold()).isEqualTo(2);

        JsonNode second = read(mvc.perform(post(API + "/orders/{no}/refund-applications", orderNo)
                        .header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", requestId("reject-apply-2"),
                                "reason", "补充材料后再申请"))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isCreated())
                .andReturn());
        assertThat(second.path("attemptNo").asInt()).isEqualTo(2);
        assertThat(orderStatus(orderNo)).isEqualTo("REFUND_REVIEWING");
    }

    // ---------- 13. 旧订单策略与迁移回填 ----------

    @Test
    void backfillsLegacyPolicyByExactRefundRuleText() throws Exception {
        assertThat(count("SELECT COUNT(*) FROM ticket_orders WHERE refund_policy_code = 'LEGACY_UNSPECIFIED'"
                + " AND BINARY refund_rule IN (:a, :b)", null)).isZero();
        assertThat(count("SELECT COUNT(*) FROM session_ticket_types WHERE refund_policy_code = 'LEGACY_UNSPECIFIED'"
                + " AND BINARY refund_rule IN (:a, :b)", null)).isZero();

        long migratedSample = count("SELECT COUNT(*) FROM ticket_orders WHERE order_no = :no", null,
                "TB-CDA521DBAA904E35B22A89CC8FCC5349");
        if (migratedSample == 1) {
            assertThat(jdbc.sql("SELECT refund_policy_code FROM ticket_orders WHERE order_no = :no")
                    .param("no", "TB-CDA521DBAA904E35B22A89CC8FCC5349").query(String.class).single())
                    .isEqualTo("FULL_REFUND_BEFORE_START");
        }

        String token = visitor("legacy");
        String orderNo = paidOrder(token, "legacy");
        jdbc.sql("""
                UPDATE ticket_orders SET refund_policy_code = 'LEGACY_UNSPECIFIED', refund_rule = '自定义历史退票规则'
                WHERE order_no = :no
                """).param("no", orderNo).update();
        mvc.perform(post(API + "/orders/{no}/refund-applications", orderNo).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", requestId("legacy-apply")))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code")
                        .value("REFUND_POLICY_MISSING"));
        assertThat(count("SELECT COUNT(*) FROM session_ticket_types WHERE session_id = :id"
                + " AND refund_policy_code = 'FULL_REFUND_BEFORE_START'", null)).isEqualTo(1);
    }

    // ---------- 辅助 ----------

    private String requestId(String tag) {
        return "m22-" + suffix.toLowerCase(Locale.ROOT) + "-" + tag;
    }

    private void moveTo(Instant instant) {
        cursor = instant;
        when(clock.instant()).thenReturn(cursor);
    }

    private void advance(long seconds) {
        moveTo(cursor.plusSeconds(seconds));
    }

    private String visitor(String role) throws Exception {
        String username = ("m22v" + suffix.substring(0, 8) + role).toLowerCase(Locale.ROOT);
        lastUsername = username;
        accounts.add(username);
        mvc.perform(post(API + "/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", username, "password", TOURIST_PASSWORD))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isCreated());
        return login("/auth/login", username, TOURIST_PASSWORD);
    }

    private String admin() throws Exception {
        return login("/admin/auth/login", "m22_it_admin", ADMIN_PASSWORD);
    }

    private String checker(String role) throws Exception {
        String username = ("m22c" + suffix.substring(0, 8) + role).toLowerCase(Locale.ROOT);
        accounts.add(username);
        mvc.perform(post(API + "/admin/checkers").header("Authorization", admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", requestId("checker-" + role),
                                "username", username, "password", CHECKER_PASSWORD,
                                "attractionCodes", List.of(attractionCode)))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isCreated());
        return login("/checker/auth/login", username, CHECKER_PASSWORD);
    }

    private String login(String endpoint, String username, String password) throws Exception {
        MvcResult result = mvc.perform(post(API + endpoint).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", username, "password", password))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn();
        return "Bearer " + read(result).path("token").asText();
    }

    private String paidOrder(String token, String tag) throws Exception {
        return paidOrder(token, tag, 2);
    }

    private String paidOrder(String token, String tag, int quantity) throws Exception {
        advance(30);
        MvcResult created = mvc.perform(post(API + "/orders").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", requestId(tag + "-order"),
                                "sessionCode", sessionCode, "ticketTypeCode", "ADULT", "quantity", quantity))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isCreated())
                .andReturn();
        JsonNode order = read(created);
        String orderNo = order.path("orderNo").asText();
        advance(30);
        mvc.perform(post(API + "/orders/{no}/mock-payment", orderNo).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", requestId(tag + "-pay"),
                                "amountFen", order.path("totalPriceFen").asLong()))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
        return orderNo;
    }

    private String apply(String token, String orderNo, String request, String reason) throws Exception {
        MvcResult result = mvc.perform(post(API + "/orders/{no}/refund-applications", orderNo)
                        .header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", request, "reason", reason))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isCreated())
                .andReturn();
        return read(result).path("refundNo").asText();
    }

    private JsonNode approve(String adminToken, String refundNo, String request) throws Exception {
        MvcResult result = mvc.perform(post(API + "/admin/refund-applications/{no}/approval", refundNo)
                        .header("Authorization", adminToken).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", request))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isAccepted())
                .andReturn();
        return read(result);
    }

    private String refundNoOf(String orderNo) {
        return jdbc.sql("SELECT refund_no FROM refund_requests WHERE order_id ="
                + " (SELECT id FROM ticket_orders WHERE order_no = :no) AND status = 'PENDING_REVIEW'")
                .param("no", orderNo).query(String.class).single();
    }

    private int status(org.springframework.test.web.servlet.RequestBuilder builder) throws Exception {
        return mvc.perform(builder).andReturn().getResponse().getStatus();
    }

    private JsonNode read(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    private String orderStatus(String orderNo) {
        return jdbc.sql("SELECT status FROM ticket_orders WHERE order_no = :no")
                .param("no", orderNo).query(String.class).single();
    }

    private int sold() {
        return jdbc.sql("SELECT sold_count FROM visit_sessions WHERE id = :id")
                .param("id", sessionId).query(Integer.class).single();
    }

    private int available() {
        return jdbc.sql("SELECT available_count FROM visit_sessions WHERE id = :id")
                .param("id", sessionId).query(Integer.class).single();
    }

    private List<String> ticketStatuses(String orderNo) {
        return jdbc.sql("""
                SELECT t.status FROM electronic_tickets t JOIN ticket_orders o ON o.id = t.order_id
                WHERE o.order_no = :no ORDER BY t.ordinal
                """).param("no", orderNo).query(String.class).list();
    }

    private int quotaEventCount(String kind, String orderNo) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM session_quota_events e JOIN ticket_orders o ON o.id = e.order_id
                WHERE e.event_kind = :kind AND o.order_no = :no
                """).param("kind", kind).param("no", orderNo).query(Integer.class).single();
    }

    private long count(String sql, String orderNo) {
        return count(sql, orderNo, null);
    }

    private long count(String sql, String orderNo, String aliasOrderNo) {
        var spec = jdbc.sql(sql);
        if (sql.contains(":id")) {
            spec = spec.param("id", sessionId);
        }
        if (sql.contains(":a")) {
            spec = spec.param("a", RULE_WITH_PERIOD).param("b", RULE_WITHOUT_PERIOD);
        }
        String bound = aliasOrderNo != null ? aliasOrderNo : orderNo;
        if (bound != null && sql.contains(":no")) {
            spec = spec.param("no", bound);
        }
        return spec.query(Long.class).single();
    }
}
