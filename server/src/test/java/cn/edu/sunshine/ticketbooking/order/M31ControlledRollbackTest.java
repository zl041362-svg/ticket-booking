package cn.edu.sunshine.ticketbooking.order;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.test.web.servlet.RequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * M3.1 受控回滚：退款执行在"票已作废、票额已回补"之后注入 {@link RefundInjection.InjectedRollback}。
 *
 * <p>证明整笔事务（退款流水、REFUND_SUCCEEDED 转换、VOIDED 事件、票状态、sold）同时回滚，
 * 订单仍停在 REFUNDING；随后把注入切回 NONE 再扫一次，证明失败可续跑、且只产生一份有效增量。
 *
 * <p>独立场次 M31-RB-001，与主场景三单互不影响。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:mysql://127.0.0.1:3306/ticket_booking_m31",
        "ticketing.close.scan-enabled=false",
        "ticketing.refund.scan-enabled=false",
        "ticketing.refund.injection=ROLLBACK_AFTER_TICKETS",
        "TICKET_ADMIN_USERNAME=m31_it_admin",
        "TICKET_ADMIN_PASSWORD=Integration-only-M31-Admin-42"
})
@AutoConfigureMockMvc
@ActiveProfiles("local")
@EnabledIfEnvironmentVariable(named = "TICKET_BOOKING_VERIFY_DB", matches = "true")
class M31ControlledRollbackTest {
    private static final String API = "/api/v1";
    private static final String ATTRACTION = "M31RBA";
    private static final String SESSION = "M31-RB-001";
    private static final String ADMIN_USERNAME = "m31_it_admin";
    private static final String ADMIN_PASSWORD = "Integration-only-M31-Admin-42";
    private static final String TOURIST_PASSWORD = "Integration-only-M31-Tourist-42";
    private static final String TOURIST = "m31_rb_tourist";
    private static final String REFUND_RULE = "场次开始前且整单未核销，可申请整单退票。";
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");

    private static final Instant T_2000 = at("2026-12-20T20:00:00");
    private static final Instant T_2001 = at("2026-12-20T20:01:00");
    private static final Instant T_1200 = at("2026-12-21T12:00:00");
    private static final Instant T_1201 = at("2026-12-21T12:01:00");
    private static final Instant T_1202 = at("2026-12-21T12:02:00");
    private static final Instant T_1203 = at("2026-12-21T12:03:00");

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcClient jdbc;
    @Autowired private RefundRecoveryScanner refundScanner;
    @Autowired private RefundInjection injection;
    @MockitoBean private Clock clock;

    private Instant cursor;
    private long sessionId;

    @BeforeEach
    void cleanFixtures() {
        moveTo(T_2000);
        jdbc.sql("DELETE FROM operation_logs WHERE request_id LIKE 'rb31-%'").update();
        deleteSessionRows(SESSION);
        deleteAccount(TOURIST);
        Long attractionId = jdbc.sql("SELECT id FROM attractions WHERE code = :code")
                .param("code", ATTRACTION).query(Long.class).optional().orElse(null);
        if (attractionId != null) {
            jdbc.sql("DELETE FROM attraction_checker_grants WHERE attraction_id = :id")
                    .param("id", attractionId).update();
            jdbc.sql("DELETE FROM operation_logs WHERE attraction_id = :id")
                    .param("id", attractionId).update();
            jdbc.sql("DELETE FROM attractions WHERE id = :id").param("id", attractionId).update();
        }
        injection.setModeForTest(RefundInjection.Mode.ROLLBACK_AFTER_TICKETS);
        moveTo(T_2000);
        sessionId = 0;
    }

    @Test
    void injectedRollbackLeavesZeroEffectiveIncrementAndCanResume() throws Exception {
        // 准备：景点、场次、票种、退票策略、游客、下单、支付，全部走真实接口。
        moveTo(T_2000);
        String admin = login("/admin/auth/login", ADMIN_USERNAME, ADMIN_PASSWORD);
        assertThat(postJson("/admin/attractions", admin, body(
                "requestId", "rb31-attraction", "code", ATTRACTION, "name", "M3.1 回滚验收景区",
                "region", "测试省回滚市", "description", "M3.1 回滚验收夹具",
                "openingHours", "08:00-18:00", "notice", "M3.1 回滚验收公告",
                "refundRule", REFUND_RULE)).status()).isEqualTo(201);
        assertThat(postJson("/admin/sessions", admin, body(
                "requestId", "rb31-session", "sessionCode", SESSION, "attractionCode", ATTRACTION,
                "startsAt", "2026-12-21T14:00:00+08:00", "endsAt", "2026-12-21T15:00:00+08:00",
                "salesCutoffAt", "2026-12-21T13:55:00+08:00", "capacity", 4,
                "reason", "M3.1 回滚验收建场")).status()).isEqualTo(201);
        sessionId = jdbc.sql("SELECT id FROM visit_sessions WHERE code = :code")
                .param("code", SESSION).query(Long.class).single();
        assertThat(postJson("/admin/sessions/" + SESSION + "/ticket-types", admin, body(
                "requestId", "rb31-type", "code", "ADULT", "name", "普通票", "unitPriceFen", 8000,
                "refundRule", REFUND_RULE)).status()).isEqualTo(201);
        assertThat(call(put(API + "/admin/sessions/" + SESSION + "/ticket-types/ADULT/refund-policy")
                .header("Authorization", admin).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(body("requestId", "rb31-policy",
                        "code", "FULL_REFUND_BEFORE_START")))).status()).isEqualTo(200);

        registerTourist();
        String tourist = login("/auth/login", TOURIST, TOURIST_PASSWORD);
        Call created = postJson("/orders", tourist, body(
                "requestId", "rb31-order", "sessionCode", SESSION, "ticketTypeCode", "ADULT", "quantity", 2));
        assertThat(created.status()).as("下单，响应体 " + created.body()).isEqualTo(201);
        String orderNo = created.body().path("orderNo").asText();
        moveTo(T_2001);
        Call paid = postJson("/orders/" + orderNo + "/mock-payment", tourist, body(
                "requestId", "rb31-pay", "amountFen", 16000));
        assertThat(paid.status()).as("支付，响应体 " + paid.body()).isEqualTo(200);
        assertThat(balance()).containsExactly(4, 2, 0, 2);

        // 申请 + 批准：订单进入 REFUNDING。
        moveTo(T_1200);
        tourist = login("/auth/login", TOURIST, TOURIST_PASSWORD);
        Call applied = postJson("/orders/" + orderNo + "/refund-applications", tourist, body(
                "requestId", "rb31-apply"));
        assertThat(applied.status()).as("退票申请，响应体 " + applied.body()).isEqualTo(201);
        String refundNo = applied.body().path("refundNo").asText();
        moveTo(T_1201);
        admin = login("/admin/auth/login", ADMIN_USERNAME, ADMIN_PASSWORD);
        Call approved = postJson("/admin/refund-applications/" + refundNo + "/approval", admin, body(
                "requestId", "rb31-approve"));
        assertThat(approved.status()).as("批准，响应体 " + approved.body()).isEqualTo(202);
        assertThat(orderStatus(orderNo)).isEqualTo("REFUNDING");
        assertThat(balance()).containsExactly(4, 2, 0, 2);

        // 注入回滚：票已 VOID、票额已回补之后抛异常，整笔事务回滚。
        moveTo(T_1202);
        String before = fingerprint();
        refundScanner.scanOnce();
        String after = fingerprint();
        assertThat(after).as("受控回滚后九张表必须零增量").isEqualTo(before);
        assertThat(orderStatus(orderNo)).as("订单仍停在 REFUNDING").isEqualTo("REFUNDING");
        assertThat(ticketStatuses(orderNo)).containsExactly("UNUSED", "UNUSED");
        assertThat(balance()).as("sold 仍为 2").containsExactly(4, 2, 0, 2);
        assertThat(countRefunds(orderNo)).isZero();
        assertThat(count("""
                SELECT COUNT(*) FROM order_state_transitions t JOIN ticket_orders o ON o.id = t.order_id
                WHERE o.order_no = :no AND t.event_kind = 'REFUND_SUCCEEDED'
                """, "no", orderNo)).isZero();
        assertThat(count("""
                SELECT COUNT(*) FROM electronic_ticket_events e
                JOIN electronic_tickets t ON t.id = e.ticket_id
                JOIN ticket_orders o ON o.id = t.order_id
                WHERE o.order_no = :no AND e.event_kind = 'VOIDED'
                """, "no", orderNo)).isZero();
        assertThat(refundRequestStatus(orderNo)).isEqualTo("APPROVED");

        // 切回 NONE 再扫：同一申请可续跑，恰好产生一份有效退款。
        moveTo(T_1203);
        injection.setModeForTest(RefundInjection.Mode.NONE);
        refundScanner.scanOnce();
        assertThat(orderStatus(orderNo)).isEqualTo("REFUNDED");
        assertThat(ticketStatuses(orderNo)).containsExactly("VOID", "VOID");
        assertThat(balance()).containsExactly(4, 4, 0, 0);
        assertThat(countRefunds(orderNo)).isEqualTo(1);
        assertThat(refundAmount(orderNo)).isEqualTo(16000);
        assertThat(count("""
                SELECT COUNT(*) FROM order_state_transitions t JOIN ticket_orders o ON o.id = t.order_id
                WHERE o.order_no = :no AND t.event_kind = 'REFUND_SUCCEEDED'
                """, "no", orderNo)).isEqualTo(1);
        assertThat(count("""
                SELECT COUNT(*) FROM electronic_ticket_events e
                JOIN electronic_tickets t ON t.id = e.ticket_id
                JOIN ticket_orders o ON o.id = t.order_id
                WHERE o.order_no = :no AND e.event_kind = 'VOIDED'
                """, "no", orderNo)).isEqualTo(2);
        assertThat(count("""
                SELECT COUNT(*) FROM session_quota_events e JOIN ticket_orders o ON o.id = e.order_id
                WHERE o.order_no = :no AND e.event_kind = 'ORDER_REFUNDED'
                """, "no", orderNo)).isEqualTo(1);
        assertThat(count("""
                SELECT COUNT(*) FROM order_state_transitions t JOIN ticket_orders o ON o.id = t.order_id
                WHERE o.order_no = :no
                """, "no", orderNo)).isEqualTo(5);

        Map<String, Object> ledger = new LinkedHashMap<>();
        ledger.put("sessionCode", SESSION);
        ledger.put("orderNo", orderNo);
        ledger.put("refundNo", refundNo);
        ledger.put("rollbackFingerprint", after);
        ledger.put("resumedStatus", orderStatus(orderNo));
        ledger.put("resumedSold", balance()[3]);
        System.out.println("M31 ROLLBACK " + json.writeValueAsString(ledger));
    }

    // ---------- 查询 ----------

    private int[] balance() {
        return jdbc.sql("SELECT capacity, available_count, reserved_count, sold_count FROM visit_sessions"
                        + " WHERE id = :id").param("id", sessionId)
                .query((rs, index) -> new int[]{rs.getInt("capacity"), rs.getInt("available_count"),
                        rs.getInt("reserved_count"), rs.getInt("sold_count")})
                .single();
    }

    private String orderStatus(String orderNo) {
        return jdbc.sql("SELECT status FROM ticket_orders WHERE order_no = :no")
                .param("no", orderNo).query(String.class).single();
    }

    private List<String> ticketStatuses(String orderNo) {
        return jdbc.sql("""
                SELECT t.status FROM electronic_tickets t JOIN ticket_orders o ON o.id = t.order_id
                WHERE o.order_no = :no ORDER BY t.ordinal
                """).param("no", orderNo).query(String.class).list();
    }

    private String refundRequestStatus(String orderNo) {
        return jdbc.sql("""
                SELECT r.status FROM refund_requests r JOIN ticket_orders o ON o.id = r.order_id
                WHERE o.order_no = :no
                """).param("no", orderNo).query(String.class).single();
    }

    private int countRefunds(String orderNo) {
        return count("""
                SELECT COUNT(*) FROM refund_transactions x JOIN ticket_orders o ON o.id = x.order_id
                WHERE o.order_no = :no
                """, "no", orderNo);
    }

    private long refundAmount(String orderNo) {
        return jdbc.sql("""
                SELECT x.amount_fen FROM refund_transactions x JOIN ticket_orders o ON o.id = x.order_id
                WHERE o.order_no = :no
                """).param("no", orderNo).query(Long.class).single();
    }

    private int count(String sql, String paramName, Object value) {
        return jdbc.sql(sql).param(paramName, value).query(Integer.class).single();
    }

    /** 与主场景同一套九表指纹；只覆盖本场次。 */
    private String fingerprint() {
        return jdbc.sql("""
                SELECT CONCAT_WS('|',
                  (SELECT CONCAT(COUNT(*), ':', COALESCE(GROUP_CONCAT(CONCAT(e.event_kind, '/', e.capacity, '/',
                          e.reserved_count, '/', e.sold_count) ORDER BY e.id SEPARATOR ','), ''))
                     FROM session_quota_events e WHERE e.session_id = :sid),
                  (SELECT CONCAT(COUNT(*), ':', COALESCE(GROUP_CONCAT(CONCAT(o.order_no, '/', o.status, '/',
                          o.total_price_fen) ORDER BY o.id SEPARATOR ','), ''))
                     FROM ticket_orders o WHERE o.session_id = :sid),
                  (SELECT CONCAT(COUNT(*), ':', COALESCE(GROUP_CONCAT(CONCAT(p.payment_no, '/', p.amount_fen)
                          ORDER BY p.id SEPARATOR ','), ''))
                     FROM mock_payments p JOIN ticket_orders o ON o.id = p.order_id WHERE o.session_id = :sid),
                  (SELECT CONCAT(COUNT(*), ':', COALESCE(GROUP_CONCAT(CONCAT(t.ticket_code, '/', t.status)
                          ORDER BY t.id SEPARATOR ','), ''))
                     FROM electronic_tickets t JOIN ticket_orders o ON o.id = t.order_id WHERE o.session_id = :sid),
                  (SELECT CONCAT(COUNT(*), ':', COALESCE(GROUP_CONCAT(CONCAT(v.ticket_id, '/', v.event_kind)
                          ORDER BY v.id SEPARATOR ','), ''))
                     FROM electronic_ticket_events v JOIN electronic_tickets t ON t.id = v.ticket_id
                     JOIN ticket_orders o ON o.id = t.order_id WHERE o.session_id = :sid),
                  (SELECT CONCAT(COUNT(*), ':', COALESCE(GROUP_CONCAT(CONCAT(r.refund_no, '/', r.status, '/',
                          r.attempt_no) ORDER BY r.id SEPARATOR ','), ''))
                     FROM refund_requests r JOIN ticket_orders o ON o.id = r.order_id WHERE o.session_id = :sid),
                  (SELECT CONCAT(COUNT(*), ':', COALESCE(GROUP_CONCAT(CONCAT(x.refund_no, '/', x.amount_fen)
                          ORDER BY x.id SEPARATOR ','), ''))
                     FROM refund_transactions x JOIN ticket_orders o ON o.id = x.order_id WHERE o.session_id = :sid),
                  (SELECT CONCAT(COUNT(*), ':', COALESCE(GROUP_CONCAT(CONCAT(d.redemption_no, '/',
                          d.request_id, '/', d.used_count) ORDER BY d.id SEPARATOR ','), ''))
                     FROM ticket_redemptions d JOIN electronic_tickets t ON t.id = d.ticket_id
                     JOIN ticket_orders o ON o.id = t.order_id WHERE o.session_id = :sid),
                  (SELECT CONCAT(COUNT(*), ':', COALESCE(GROUP_CONCAT(CONCAT(s.seq_no, '/', s.event_kind, '/',
                          COALESCE(s.from_status, 'NULL'), '/', s.to_status) ORDER BY s.id SEPARATOR ','), ''))
                     FROM order_state_transitions s JOIN ticket_orders o ON o.id = s.order_id
                     WHERE o.session_id = :sid))
                """).param("sid", sessionId).query(String.class).single();
    }

    // ---------- HTTP ----------

    private record Call(int status, JsonNode body) { }

    private Call call(RequestBuilder builder) throws Exception {
        MvcResult result = mvc.perform(builder).andReturn();
        byte[] content = result.getResponse().getContentAsByteArray();
        return new Call(result.getResponse().getStatus(), content.length == 0 ? null : json.readTree(content));
    }

    private Call postJson(String path, String token, Map<String, Object> body) throws Exception {
        return call(post(API + path).header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body)));
    }

    private void registerTourist() throws Exception {
        Call registered = call(post(API + "/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(body("username", TOURIST, "password", TOURIST_PASSWORD))));
        assertThat(registered.status()).as("注册，响应体 " + registered.body()).isEqualTo(201);
    }

    private String login(String endpoint, String username, String password) throws Exception {
        MvcResult result = mvc.perform(post(API + endpoint).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(body("username", username, "password", password))))
                .andReturn();
        JsonNode body = json.readTree(result.getResponse().getContentAsByteArray());
        assertThat(result.getResponse().getStatus()).as("登录 " + username + "，响应体 " + body).isEqualTo(200);
        return "Bearer " + body.path("token").asText();
    }

    // ---------- 夹具清理 ----------

    private void deleteSessionRows(String sessionCode) {
        Long id = jdbc.sql("SELECT id FROM visit_sessions WHERE code = :code")
                .param("code", sessionCode).query(Long.class).optional().orElse(null);
        if (id == null) {
            return;
        }
        Long attractionId = jdbc.sql("SELECT attraction_id FROM visit_sessions WHERE id = :id")
                .param("id", id).query(Long.class).single();
        jdbc.sql("""
                DELETE FROM ticket_redemptions WHERE ticket_id IN (
                    SELECT t.id FROM electronic_tickets t JOIN ticket_orders o ON o.id = t.order_id
                    WHERE o.session_id = :sid)
                """).param("sid", id).update();
        jdbc.sql("DELETE FROM ticket_redemptions WHERE attraction_id = :aid")
                .param("aid", attractionId).update();
        jdbc.sql("""
                DELETE FROM electronic_ticket_events WHERE ticket_id IN (
                    SELECT t.id FROM electronic_tickets t JOIN ticket_orders o ON o.id = t.order_id
                    WHERE o.session_id = :sid)
                """).param("sid", id).update();
        jdbc.sql("""
                DELETE FROM electronic_tickets WHERE order_id IN
                    (SELECT id FROM ticket_orders WHERE session_id = :sid)
                """).param("sid", id).update();
        jdbc.sql("""
                DELETE FROM refund_transactions WHERE order_id IN
                    (SELECT id FROM ticket_orders WHERE session_id = :sid)
                """).param("sid", id).update();
        jdbc.sql("""
                DELETE FROM refund_requests WHERE order_id IN
                    (SELECT id FROM ticket_orders WHERE session_id = :sid)
                """).param("sid", id).update();
        jdbc.sql("""
                DELETE FROM mock_payments WHERE order_id IN
                    (SELECT id FROM ticket_orders WHERE session_id = :sid)
                """).param("sid", id).update();
        jdbc.sql("""
                DELETE FROM order_state_transitions WHERE order_id IN
                    (SELECT id FROM ticket_orders WHERE session_id = :sid)
                """).param("sid", id).update();
        jdbc.sql("DELETE FROM session_quota_events WHERE session_id = :sid").param("sid", id).update();
        jdbc.sql("DELETE FROM ticket_orders WHERE session_id = :sid").param("sid", id).update();
        jdbc.sql("DELETE FROM session_ticket_types WHERE session_id = :sid").param("sid", id).update();
        jdbc.sql("DELETE FROM visit_sessions WHERE id = :sid").param("sid", id).update();
    }

    private void deleteAccount(String username) {
        jdbc.sql("DELETE FROM operation_logs WHERE actor_account_id IN"
                + " (SELECT id FROM accounts WHERE username = :name)").param("name", username).update();
        jdbc.sql("DELETE FROM attraction_checker_grants WHERE account_id IN"
                + " (SELECT id FROM accounts WHERE username = :name)").param("name", username).update();
        jdbc.sql("DELETE FROM account_sessions WHERE account_id IN"
                + " (SELECT id FROM accounts WHERE username = :name)").param("name", username).update();
        jdbc.sql("DELETE FROM accounts WHERE username = :name").param("name", username).update();
    }

    // ---------- 时钟与工具 ----------

    private void moveTo(Instant instant) {
        cursor = instant;
        when(clock.instant()).thenReturn(cursor);
    }

    private static Instant at(String beijingLocal) {
        return LocalDateTime.parse(beijingLocal).atZone(BEIJING).toInstant();
    }

    private static Map<String, Object> body(Object... pairs) {
        Map<String, Object> body = new LinkedHashMap<>();
        for (int index = 0; index < pairs.length; index += 2) {
            body.put((String) pairs[index], pairs[index + 1]);
        }
        return body;
    }
}
