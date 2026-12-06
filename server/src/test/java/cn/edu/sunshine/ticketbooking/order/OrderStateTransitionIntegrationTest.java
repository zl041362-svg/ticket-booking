package cn.edu.sunshine.ticketbooking.order;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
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
import org.springframework.test.web.servlet.RequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * M3.1 订单状态转换流水（V14）的真实 MySQL 集成测试。
 *
 * <p>覆盖订单全链路的每一次状态变更：创建、支付、超时关单、取消、退票申请、批准、驳回、
 * 退款成功、渠道失败恢复，逐行核对 {@code event_kind / from_status / to_status / seq_no /
 * occurred_at_utc / actor_ref / request_id / source_ref / reason}。
 *
 * <p>夹具约定：
 * <ul>
 *   <li>独立库 {@code ticket_booking_m31}，不读写 {@code ticket_booking_test}、演示库。</li>
 *   <li>每个测试方法自带景点、场次、订单，全部以 {@code m31t-<随机>} 前缀命名；
 *       {@code @AfterEach} 按外键顺序清理本方法数据（含 {@code order_state_transitions}）。</li>
 *   <li>时钟由 {@code @MockitoBean Clock} 驱动：每一步先换时钟再发请求，
 *       所以 {@code occurred_at_utc} 与对应业务表的时刻列必须逐微秒相等。</li>
 *   <li>超时关单直接调用 {@link OrderCloseService#expire(long)}（关单扫描 Bean 在本类被
 *       {@code ticketing.close.scan-enabled=false} 关闭），退款执行走 {@link RefundRecoveryScanner#scanOnce()}。</li>
 * </ul>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:mysql://127.0.0.1:3306/ticket_booking_m31",
        "ticketing.close.scan-enabled=false",
        "ticketing.refund.scan-enabled=false",
        "ticketing.refund.injection=NONE",
        "TICKET_ADMIN_USERNAME=m31_it_admin",
        "TICKET_ADMIN_PASSWORD=Integration-only-M31-Admin-42"
})
@AutoConfigureMockMvc
@ActiveProfiles("local")
@EnabledIfEnvironmentVariable(named = "TICKET_BOOKING_VERIFY_DB", matches = "true")
class OrderStateTransitionIntegrationTest {
    private static final String API = "/api/v1";
    private static final String ADMIN_USERNAME = "m31_it_admin";
    private static final String ADMIN_PASSWORD = "Integration-only-M31-Admin-42";
    private static final String TOURIST_PASSWORD = "Integration-only-M31-Tourist-42";
    private static final String REFUND_RULE = "场次开始前且整单未核销，可申请整单退票。";
    private static final String REFUND_FAILED = "REFUND_FAILED";

    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final LocalDateTime SESSION_START = LocalDateTime.of(2031, 5, 2, 10, 0);
    private static final LocalDateTime SESSION_END = LocalDateTime.of(2031, 5, 2, 11, 0);
    /** 北京 2031-05-02 08:30，早于售票截止 09:55，用于建场、下单、支付与退票申请。 */
    private static final Instant BASE = Instant.parse("2031-05-02T00:30:00Z");
    /** 下单后 15 分钟的支付到期时刻。 */
    private static final Instant PAY_DEADLINE = BASE.plusSeconds(15 * 60);

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcClient jdbc;
    @Autowired private SessionQuotaCommands quota;
    @Autowired private OrderCloseService closes;
    @Autowired private RefundRecoveryScanner refundScanner;
    @Autowired private RefundInjection injection;
    @MockitoBean private Clock clock;

    private String suffix;
    private String attractionCode;
    private String sessionCode;
    private long sessionId;
    private long attractionId;
    private final List<String> usernames = new ArrayList<>();
    private Instant cursor;
    private String lastUsername;
    private String adminToken;

    @BeforeEach
    void prepare() {
        suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase(Locale.ROOT);
        attractionCode = "M31A-" + suffix;
        sessionCode = "M31S-" + suffix;
        moveTo(BASE);
        jdbc.sql("""
                INSERT INTO attractions (code, name, region, description, opening_hours, notice, refund_rule)
                VALUES (:code, 'M3.1 状态转换测试景区', '测试省流水市', '状态转换流水测试', '08:00-18:00',
                        '状态转换流水测试公告', :rule)
                """).param("code", attractionCode).param("rule", REFUND_RULE).update();
        attractionId = jdbc.sql("SELECT id FROM attractions WHERE code = :code")
                .param("code", attractionCode).query(Long.class).single();
        moveTo(BASE);
        quota.create(new SessionQuotaCommands.NewSession(sessionCode, attractionId, SESSION_START,
                SESSION_END, SESSION_START.minusMinutes(5), 20, "m31t-fixture"), "M3.1 状态转换夹具");
        sessionId = jdbc.sql("SELECT id FROM visit_sessions WHERE code = :code")
                .param("code", sessionCode).query(Long.class).single();
        jdbc.sql("""
                INSERT INTO session_ticket_types (session_id, code, name, unit_price_fen, refund_rule)
                VALUES (:id, 'ADULT', '普通票', 8000, :rule)
                """).param("id", sessionId).param("rule", REFUND_RULE).update();
        moveTo(BASE);
    }

    @AfterEach
    void cleanUp() {
        if (suffix == null) {
            return;
        }
        injection.resetForTest();
        String prefix = "m31t-" + suffix.toLowerCase(Locale.ROOT) + "%";
        jdbc.sql("""
                DELETE FROM order_state_transitions WHERE order_id IN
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
                DELETE FROM refund_transactions WHERE order_id IN
                    (SELECT id FROM ticket_orders WHERE session_id = :id)
                """).param("id", sessionId).update();
        jdbc.sql("""
                DELETE FROM refund_requests WHERE order_id IN
                    (SELECT id FROM ticket_orders WHERE session_id = :id)
                """).param("id", sessionId).update();
        jdbc.sql("""
                DELETE FROM mock_payments WHERE order_id IN
                    (SELECT id FROM ticket_orders WHERE session_id = :id)
                """).param("id", sessionId).update();
        jdbc.sql("DELETE FROM session_quota_events WHERE session_id = :id").param("id", sessionId).update();
        jdbc.sql("DELETE FROM ticket_orders WHERE session_id = :id").param("id", sessionId).update();
        jdbc.sql("DELETE FROM session_ticket_types WHERE session_id = :id").param("id", sessionId).update();
        jdbc.sql("DELETE FROM visit_sessions WHERE id = :id").param("id", sessionId).update();
        jdbc.sql("DELETE FROM operation_logs WHERE request_id LIKE :prefix")
                .param("prefix", prefix).update();
        for (String name : usernames) {
            jdbc.sql("""
                    DELETE FROM attraction_checker_grants WHERE account_id IN
                        (SELECT id FROM accounts WHERE username = :name)
                    """).param("name", name).update();
            jdbc.sql("""
                    DELETE FROM account_sessions WHERE account_id IN
                        (SELECT id FROM accounts WHERE username = :name)
                    """).param("name", name).update();
            jdbc.sql("DELETE FROM accounts WHERE username = :name").param("name", name).update();
        }
        jdbc.sql("DELETE FROM attractions WHERE id = :id").param("id", attractionId).update();
    }

    // ---------- 1. 全链路：创建 → 支付 → 申请 → 批准 → 退款成功 ----------

    @Test
    void recordsFiveTransitionsInOrderWithMatchingBusinessInstants() throws Exception {
        String tourist = visitor("chain");
        long touristId = accountId(lastUsername);
        String orderNo = createOrder(tourist, "chain", 2);
        long amount = amountOf(orderNo);

        moveTo(BASE.plusSeconds(60));
        pay(tourist, orderNo, "chain-pay", amount);

        moveTo(BASE.plusSeconds(120));
        String refundNo = applyRefund(tourist, orderNo, "chain-apply");

        moveTo(BASE.plusSeconds(180));
        approve(admin(), refundNo, "chain-approve");

        moveTo(BASE.plusSeconds(240));
        refundScanner.scanOnce();
        assertThat(orderStatus(orderNo)).isEqualTo("REFUNDED");

        List<Transition> rows = transitions(orderNo);
        assertThat(rows).hasSize(5);
        assertThat(rows).extracting(Transition::seqNo).containsExactly(1, 2, 3, 4, 5);
        assertThat(rows).extracting(Transition::kind).containsExactly("ORDER_CREATED",
                "PAYMENT_SUCCEEDED", "REFUND_REVIEW_STARTED", "REFUND_APPROVED", "REFUND_SUCCEEDED");
        assertThat(rows).extracting(Transition::fromStatus).containsExactly(null, "PENDING_PAYMENT",
                "PAID", "REFUND_REVIEWING", "REFUNDING");
        assertThat(rows).extracting(Transition::toStatus).containsExactly("PENDING_PAYMENT", "PAID",
                "REFUND_REVIEWING", "REFUNDING", "REFUNDED");

        // 业务时刻逐微秒等于各业务表的时刻列（同一 clock.instant()，未二次取时）。
        assertThat(rows.get(0).occurredAt()).isEqualTo(createdAtUtc(orderNo));
        assertThat(rows.get(1).occurredAt()).isEqualTo(paidAtUtc(orderNo));
        assertThat(rows.get(2).occurredAt()).isEqualTo(appliedAtUtc(refundNo));
        assertThat(rows.get(3).occurredAt()).isEqualTo(reviewedAtUtc(refundNo));
        assertThat(rows.get(4).occurredAt()).isEqualTo(refundedAtUtc(orderNo));
        assertThat(rows.get(4).occurredAt())
                .isEqualTo(jdbc.sql("SELECT refunded_at_utc FROM ticket_orders WHERE order_no = :no")
                        .param("no", orderNo).query((rs, i) -> rs.getObject(1, LocalDateTime.class)).single());

        // 操作人、请求标识、来源单号。
        assertThat(rows).extracting(Transition::actorRef).containsExactly("account:" + touristId,
                "account:" + touristId, "account:" + touristId, "account:" + accountId(ADMIN_USERNAME),
                "system:refund-scan");
        assertThat(rows).extracting(Transition::requestId).containsExactly(requestId("chain-order"),
                requestId("chain-pay"), requestId("chain-apply"), requestId("chain-approve"), null);
        assertThat(rows).extracting(Transition::sourceRef).containsExactly(null, null, refundNo, refundNo,
                refundNo);
        assertThat(rows).extracting(Transition::reason).containsOnlyNulls();
    }

    // ---------- 2. 创建 → 支付 ----------

    @Test
    void recordsCreationAndPaymentOnly() throws Exception {
        String tourist = visitor("paid");
        long touristId = accountId(lastUsername);
        String orderNo = createOrder(tourist, "paid", 2);
        long amount = amountOf(orderNo);

        moveTo(BASE.plusSeconds(60));
        pay(tourist, orderNo, "paid-pay", amount);

        List<Transition> rows = transitions(orderNo);
        assertThat(rows).hasSize(2);
        assertThat(rows).extracting(Transition::kind).containsExactly("ORDER_CREATED", "PAYMENT_SUCCEEDED");
        assertThat(rows).extracting(Transition::actorRef)
                .containsExactly("account:" + touristId, "account:" + touristId);
        assertThat(rows).extracting(Transition::requestId)
                .containsExactly(requestId("paid-order"), requestId("paid-pay"));
        assertThat(rows.get(1).occurredAt()).isEqualTo(paidAtUtc(orderNo));
        assertThat(orderStatus(orderNo)).isEqualTo("PAID");
    }

    // ---------- 3. 创建 → 超时关单扫描 ----------

    @Test
    void recordsTimeoutCloseBySystemScan() throws Exception {
        String tourist = visitor("timeout");
        String orderNo = createOrder(tourist, "timeout", 2);
        long orderId = orderId(orderNo);

        moveTo(PAY_DEADLINE);
        assertThat(closes.expire(orderId)).isTrue();

        List<Transition> rows = transitions(orderNo);
        assertThat(rows).hasSize(2);
        assertThat(rows.get(1).kind()).isEqualTo("ORDER_TIMEOUT_CLOSED");
        assertThat(rows.get(1).fromStatus()).isEqualTo("PENDING_PAYMENT");
        assertThat(rows.get(1).toStatus()).isEqualTo("CLOSED");
        assertThat(rows.get(1).actorRef()).isEqualTo("system:close-scan");
        assertThat(rows.get(1).requestId()).isNull();
        assertThat(rows.get(1).sourceRef()).isNull();
        assertThat(rows.get(1).reason()).isEqualTo("PAYMENT_TIMEOUT");
        assertThat(rows.get(1).occurredAt()).isEqualTo(closedAtUtc(orderNo));
        assertThat(orderStatus(orderNo)).isEqualTo("CLOSED");
    }

    // ---------- 4. 取消关单 ----------

    @Test
    void recordsTouristCancellation() throws Exception {
        String tourist = visitor("cancel");
        long touristId = accountId(lastUsername);
        String orderNo = createOrder(tourist, "cancel", 2);

        moveTo(BASE.plusSeconds(60));
        Call cancelled = call(post(API + "/orders/{no}/cancel", orderNo).header("Authorization", tourist)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("requestId", requestId("cancel-close")))));
        assertThat(cancelled.status()).isEqualTo(200);

        List<Transition> rows = transitions(orderNo);
        assertThat(rows).hasSize(2);
        assertThat(rows.get(1).kind()).isEqualTo("ORDER_CANCELLED");
        assertThat(rows.get(1).fromStatus()).isEqualTo("PENDING_PAYMENT");
        assertThat(rows.get(1).toStatus()).isEqualTo("CLOSED");
        assertThat(rows.get(1).actorRef()).isEqualTo("account:" + touristId);
        assertThat(rows.get(1).requestId()).isEqualTo(requestId("cancel-close"));
        assertThat(rows.get(1).reason()).isEqualTo("CANCELLED_BY_TOURIST");
        assertThat(rows.get(1).occurredAt()).isEqualTo(closedAtUtc(orderNo));
    }

    // ---------- 5. 驳回恢复 与 渠道失败恢复 ----------

    @Test
    void recordsRejectionAndChannelFailureRestore() throws Exception {
        String tourist = visitor("restore");
        String admin = admin();
        long adminId = accountId(ADMIN_USERNAME);

        // (a) 驳回：REFUND_REVIEWING → PAID。
        String rejectedOrder = createOrder(tourist, "reject", 2);
        moveTo(BASE.plusSeconds(60));
        pay(tourist, rejectedOrder, "reject-pay", amountOf(rejectedOrder));
        moveTo(BASE.plusSeconds(120));
        String rejectedRefund = applyRefund(tourist, rejectedOrder, "reject-apply");
        moveTo(BASE.plusSeconds(180));
        Call rejection = call(post(API + "/admin/refund-applications/{no}/rejection", rejectedRefund)
                .header("Authorization", admin).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("requestId", requestId("reject-review"),
                        "reason", "材料不齐，驳回"))));
        assertThat(rejection.status()).isEqualTo(200);

        List<Transition> rejectedRows = transitions(rejectedOrder);
        assertThat(rejectedRows).hasSize(4);
        Transition rejected = rejectedRows.get(3);
        assertThat(rejected.kind()).isEqualTo("REFUND_REJECTED");
        assertThat(rejected.fromStatus()).isEqualTo("REFUND_REVIEWING");
        assertThat(rejected.toStatus()).isEqualTo("PAID");
        assertThat(rejected.actorRef()).isEqualTo("account:" + adminId);
        assertThat(rejected.requestId()).isEqualTo(requestId("reject-review"));
        assertThat(rejected.sourceRef()).isEqualTo(rejectedRefund);
        assertThat(rejected.reason()).isNull();
        assertThat(rejected.occurredAt()).isEqualTo(reviewedAtUtc(rejectedRefund));
        assertThat(orderStatus(rejectedOrder)).isEqualTo("PAID");

        // (b) 渠道模拟失败：REFUNDING → PAID，reason 记渠道错误码。
        String failedOrder = createOrder(tourist, "fail", 2);
        moveTo(BASE.plusSeconds(240));
        pay(tourist, failedOrder, "fail-pay", amountOf(failedOrder));
        moveTo(BASE.plusSeconds(300));
        String failedRefund = applyRefund(tourist, failedOrder, "fail-apply");
        moveTo(BASE.plusSeconds(360));
        approve(admin, failedRefund, "fail-approve");
        injection.setModeForTest(RefundInjection.Mode.CHANNEL_FAIL);
        moveTo(BASE.plusSeconds(420));
        refundScanner.scanOnce();
        injection.resetForTest();

        List<Transition> failedRows = transitions(failedOrder);
        assertThat(failedRows).hasSize(5);
        Transition restored = failedRows.get(4);
        assertThat(restored.kind()).isEqualTo("REFUND_FAILED_RESTORED");
        assertThat(restored.fromStatus()).isEqualTo("REFUNDING");
        assertThat(restored.toStatus()).isEqualTo("PAID");
        assertThat(restored.actorRef()).isEqualTo("system:refund-scan");
        assertThat(restored.requestId()).isNull();
        assertThat(restored.sourceRef()).isEqualTo(failedRefund);
        assertThat(restored.reason()).isEqualTo(REFUND_FAILED);
        assertThat(orderStatus(failedOrder)).isEqualTo("PAID");
        assertThat(refundTransactionCount(failedOrder)).isZero();
        assertThat(failedRows).extracting(Transition::kind).doesNotContain("REFUND_SUCCEEDED");
    }

    // ---------- 6. 同请求重放不新增转换行 ----------

    @Test
    void replaysDoNotAppendTransitionRows() throws Exception {
        String tourist = visitor("replay");
        String admin = admin();
        String orderNo = createOrder(tourist, "replay", 2);
        long amount = amountOf(orderNo);

        moveTo(BASE.plusSeconds(60));
        pay(tourist, orderNo, "replay-pay", amount);
        pay(tourist, orderNo, "replay-pay", amount);   // 同标识同内容重放
        assertThat(transitions(orderNo)).hasSize(2);

        moveTo(BASE.plusSeconds(120));
        String refundNo = applyRefund(tourist, orderNo, "replay-apply");
        applyRefund(tourist, orderNo, "replay-apply");  // 重放
        assertThat(transitions(orderNo)).hasSize(3);

        moveTo(BASE.plusSeconds(180));
        approve(admin, refundNo, "replay-approve");
        approve(admin, refundNo, "replay-approve");     // 重放
        assertThat(transitions(orderNo)).hasSize(4);

        moveTo(BASE.plusSeconds(240));
        refundScanner.scanOnce();
        refundScanner.scanOnce();                        // 再扫一次不重复
        List<Transition> rows = transitions(orderNo);
        assertThat(rows).hasSize(5);
        assertThat(rows).extracting(Transition::kind).containsExactly("ORDER_CREATED",
                "PAYMENT_SUCCEEDED", "REFUND_REVIEW_STARTED", "REFUND_APPROVED", "REFUND_SUCCEEDED");
    }

    // ---------- 7. 受控回滚后不落 REFUND_SUCCEEDED ----------

    @Test
    void rolledBackRefundLeavesNoSucceededTransitionNorTransaction() throws Exception {
        String tourist = visitor("rollback");
        String admin = admin();
        String orderNo = createOrder(tourist, "rollback", 2);
        moveTo(BASE.plusSeconds(60));
        pay(tourist, orderNo, "rollback-pay", amountOf(orderNo));
        moveTo(BASE.plusSeconds(120));
        String refundNo = applyRefund(tourist, orderNo, "rollback-apply");
        moveTo(BASE.plusSeconds(180));
        approve(admin, refundNo, "rollback-approve");

        injection.setModeForTest(RefundInjection.Mode.ROLLBACK_AFTER_QUOTA);
        moveTo(BASE.plusSeconds(240));
        refundScanner.scanOnce();

        List<Transition> rows = transitions(orderNo);
        assertThat(rows).hasSize(4);
        assertThat(rows).extracting(Transition::kind).doesNotContain("REFUND_SUCCEEDED");
        assertThat(refundTransactionCount(orderNo)).isZero();
        assertThat(orderStatus(orderNo)).isEqualTo("REFUNDING");

        // 注入是一次性的：放开后同一申请可正常完成，证明回滚没有留下半个转换行。
        injection.resetForTest();
        refundScanner.scanOnce();
        assertThat(transitions(orderNo)).hasSize(5);
        assertThat(orderStatus(orderNo)).isEqualTo("REFUNDED");
        assertThat(refundTransactionCount(orderNo)).isEqualTo(1);
    }

    // ---------- 辅助：HTTP ----------

    private record Call(int status, JsonNode body) { }

    private Call call(RequestBuilder builder) throws Exception {
        MvcResult result = mvc.perform(builder).andReturn();
        byte[] content = result.getResponse().getContentAsByteArray();
        return new Call(result.getResponse().getStatus(), content.length == 0 ? null : json.readTree(content));
    }

    private String admin() throws Exception {
        if (adminToken == null) {
            adminToken = login("/admin/auth/login", ADMIN_USERNAME, ADMIN_PASSWORD);
        }
        return adminToken;
    }

    private String visitor(String role) throws Exception {
        String username = ("m31v" + suffix.substring(0, 8) + role).toLowerCase(Locale.ROOT);
        lastUsername = username;
        usernames.add(username);
        mvc.perform(post(API + "/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", username,
                                "password", TOURIST_PASSWORD))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isCreated());
        return login("/auth/login", username, TOURIST_PASSWORD);
    }

    private String login(String endpoint, String username, String password) throws Exception {
        MvcResult result = mvc.perform(post(API + endpoint).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", username, "password", password))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn();
        return "Bearer " + json.readTree(result.getResponse().getContentAsByteArray()).path("token").asText();
    }

    private String createOrder(String token, String tag, int quantity) throws Exception {
        Call created = call(post(API + "/orders").header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("requestId", requestId(tag + "-order"),
                        "sessionCode", sessionCode, "ticketTypeCode", "ADULT", "quantity", quantity))));
        assertThat(created.status()).as("下单，响应体 " + created.body()).isEqualTo(201);
        return created.body().path("orderNo").asText();
    }

    private void pay(String token, String orderNo, String tag, long amount) throws Exception {
        Call paid = call(post(API + "/orders/{no}/mock-payment", orderNo).header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("requestId", requestId(tag),
                        "amountFen", amount))));
        assertThat(paid.status()).as("支付，响应体 " + paid.body()).isEqualTo(200);
    }

    private String applyRefund(String token, String orderNo, String tag) throws Exception {
        Call applied = call(post(API + "/orders/{no}/refund-applications", orderNo)
                .header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("requestId", requestId(tag),
                        "reason", "行程变更"))));
        assertThat(applied.status()).as("退票申请，响应体 " + applied.body()).isIn(201, 200);
        return applied.body().path("refundNo").asText();
    }

    private void approve(String adminToken, String refundNo, String tag) throws Exception {
        Call approved = call(post(API + "/admin/refund-applications/{no}/approval", refundNo)
                .header("Authorization", adminToken).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("requestId", requestId(tag)))));
        assertThat(approved.status()).as("审核批准，响应体 " + approved.body()).isEqualTo(202);
    }

    // ---------- 辅助：时钟 ----------

    private void moveTo(Instant instant) {
        cursor = instant;
        when(clock.instant()).thenReturn(cursor);
    }

    private String requestId(String tag) {
        return "m31t-" + suffix.toLowerCase(Locale.ROOT) + "-" + tag;
    }

    // ---------- 辅助：读库 ----------

    private record Transition(int seqNo, String kind, String fromStatus, String toStatus,
                              LocalDateTime occurredAt, String actorRef, String requestId,
                              String sourceRef, String reason) { }

    private List<Transition> transitions(String orderNo) {
        return jdbc.sql("""
                SELECT t.seq_no, t.event_kind, t.from_status, t.to_status, t.occurred_at_utc,
                       t.actor_ref, t.request_id, t.source_ref, t.reason
                FROM order_state_transitions t
                JOIN ticket_orders o ON o.id = t.order_id
                WHERE o.order_no = :no
                ORDER BY t.seq_no
                """).param("no", orderNo)
                .query((rs, index) -> new Transition(rs.getInt("seq_no"), rs.getString("event_kind"),
                        rs.getString("from_status"), rs.getString("to_status"),
                        rs.getObject("occurred_at_utc", LocalDateTime.class), rs.getString("actor_ref"),
                        rs.getString("request_id"), rs.getString("source_ref"), rs.getString("reason")))
                .list();
    }

    private long accountId(String username) {
        return jdbc.sql("SELECT id FROM accounts WHERE username = :name")
                .param("name", username).query(Long.class).single();
    }

    private long orderId(String orderNo) {
        return jdbc.sql("SELECT id FROM ticket_orders WHERE order_no = :no")
                .param("no", orderNo).query(Long.class).single();
    }

    private long amountOf(String orderNo) {
        return jdbc.sql("SELECT total_price_fen FROM ticket_orders WHERE order_no = :no")
                .param("no", orderNo).query(Long.class).single();
    }

    private String orderStatus(String orderNo) {
        return jdbc.sql("SELECT status FROM ticket_orders WHERE order_no = :no")
                .param("no", orderNo).query(String.class).single();
    }

    private int refundTransactionCount(String orderNo) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM refund_transactions t JOIN ticket_orders o ON o.id = t.order_id
                WHERE o.order_no = :no
                """).param("no", orderNo).query(Integer.class).single();
    }

    private LocalDateTime createdAtUtc(String orderNo) {
        return singleUtc("SELECT created_at_utc FROM ticket_orders WHERE order_no = :no", orderNo);
    }

    private LocalDateTime closedAtUtc(String orderNo) {
        return singleUtc("SELECT closed_at_utc FROM ticket_orders WHERE order_no = :no", orderNo);
    }

    private LocalDateTime paidAtUtc(String orderNo) {
        return singleUtc("""
                SELECT p.paid_at_utc FROM mock_payments p JOIN ticket_orders o ON o.id = p.order_id
                WHERE o.order_no = :no
                """, orderNo);
    }

    private LocalDateTime appliedAtUtc(String refundNo) {
        return singleUtc("SELECT applied_at_utc FROM refund_requests WHERE refund_no = :no", refundNo);
    }

    private LocalDateTime reviewedAtUtc(String refundNo) {
        return singleUtc("SELECT reviewed_at_utc FROM refund_requests WHERE refund_no = :no", refundNo);
    }

    private LocalDateTime refundedAtUtc(String orderNo) {
        return singleUtc("""
                SELECT t.refunded_at_utc FROM refund_transactions t JOIN ticket_orders o ON o.id = t.order_id
                WHERE o.order_no = :no
                """, orderNo);
    }

    private LocalDateTime singleUtc(String sql, String no) {
        return jdbc.sql(sql).param("no", no)
                .query((rs, index) -> rs.getObject(1, LocalDateTime.class)).single();
    }
}
