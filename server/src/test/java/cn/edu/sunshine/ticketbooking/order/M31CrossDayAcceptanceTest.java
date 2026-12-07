package cn.edu.sunshine.ticketbooking.order;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * M3.1 跨日验收夹具：D1=2026-12-20、D2=2026-12-21（北京时间）。
 *
 * <p>全部数据由真实业务服务/HTTP + 可拨动的 {@link Clock} 产生；SQL 只用于夹具清理与读取断言。
 * 场景按契约 §7.2 的 23 个步骤执行，并在每一步核对 HTTP 结果、票额余额与零增量。
 *
 * <p>会话（8 小时）跨越 D1 23:30 → D2 11:00 会自然过期，所以 D2 09:30 用同一账号重新登录一次；
 * 重登只写 {@code account_sessions}，不属于任何统计口径，也不影响账本。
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
class M31CrossDayAcceptanceTest {
    private static final String API = "/api/v1";
    private static final String ATTRACTION = "M31A";
    private static final String SESSION = "M31-AM-001";
    private static final String ADMIN_USERNAME = "m31_it_admin";
    private static final String ADMIN_PASSWORD = "Integration-only-M31-Admin-42";
    private static final String TOURIST_PASSWORD = "Integration-only-M31-Tourist-42";
    private static final String CHECKER_PASSWORD = "Integration-only-M31-Checker-42";
    private static final String TOURIST_A = "m31_a_tourist";
    private static final String TOURIST_B = "m31_b_tourist";
    private static final String TOURIST_C = "m31_c_tourist";
    private static final String CHECKER = "checker_m31";
    private static final String REFUND_RULE = "场次开始前且整单未核销，可申请整单退票。";

    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");

    private static final Instant T_2330 = at("2026-12-20T23:30:00");
    private static final Instant T_2331 = at("2026-12-20T23:31:00");
    private static final Instant T_2332 = at("2026-12-20T23:32:00");
    private static final Instant T_2340 = at("2026-12-20T23:40:00");
    private static final Instant T_2345 = at("2026-12-20T23:45:00");
    private static final Instant T_2345_10 = at("2026-12-20T23:45:10");
    private static final Instant T_2354 = at("2026-12-20T23:54:00");
    private static final Instant T_2358 = at("2026-12-20T23:58:00");
    private static final Instant T_2358_30 = at("2026-12-20T23:58:30");
    private static final Instant T_0008 = at("2026-12-21T00:08:00");
    private static final Instant T_0930 = at("2026-12-21T09:30:00");
    private static final Instant T_0930_30 = at("2026-12-21T09:30:30");
    private static final Instant T_0931 = at("2026-12-21T09:31:00");
    private static final Instant T_0954 = at("2026-12-21T09:54:00");
    private static final Instant T_0955 = at("2026-12-21T09:55:00");
    private static final Instant T_0955_01 = at("2026-12-21T09:55:01");
    private static final Instant T_0959_59 = at("2026-12-21T09:59:59");
    private static final Instant T_1000 = at("2026-12-21T10:00:00");
    private static final Instant T_1000_30 = at("2026-12-21T10:00:30");
    private static final Instant T_1000_40 = at("2026-12-21T10:00:40");
    private static final Instant T_1100 = at("2026-12-21T11:00:00");

    private static final Instant D1_START = at("2026-12-20T00:00:00");
    private static final Instant D2_START = at("2026-12-21T00:00:00");
    private static final Instant D3_START = at("2026-12-22T00:00:00");

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcClient jdbc;
    @Autowired private RefundRecoveryScanner refundScanner;
    @Autowired private OrderCloseService closeService;
    @MockitoBean private Clock clock;

    private OrderCloseScanner closeScanner;

    private Instant cursor;
    private long sessionId;

    @BeforeEach
    void cleanFixtures() {
        // ticketing.close.scan-enabled=false removes the scheduled bean; build the very
        // same scanner over the real service so the test still drives the production path.
        closeScanner = new OrderCloseScanner(closeService);
        moveTo(T_2330);
        jdbc.sql("DELETE FROM operation_logs WHERE request_id LIKE 'm31-%'").update();
        deleteSessionRows(SESSION);
        deleteAccount(TOURIST_A);
        deleteAccount(TOURIST_B);
        deleteAccount(TOURIST_C);
        deleteAccount(CHECKER);
        Long attractionId = jdbc.sql("SELECT id FROM attractions WHERE code = :code")
                .param("code", ATTRACTION).query(Long.class).optional().orElse(null);
        if (attractionId != null) {
            jdbc.sql("DELETE FROM report_closes WHERE attraction_id = :id")
                    .param("id", attractionId).update();
            jdbc.sql("DELETE FROM attraction_checker_grants WHERE attraction_id = :id")
                    .param("id", attractionId).update();
            jdbc.sql("DELETE FROM operation_logs WHERE attraction_id = :id")
                    .param("id", attractionId).update();
            jdbc.sql("DELETE FROM attractions WHERE id = :id").param("id", attractionId).update();
        }
        moveTo(T_2330);
        sessionId = 0;
    }

    @Test
    void generatesCrossDayLedgerAndEnforcesAllInvariants() throws Exception {
        // ---------- D1 ----------
        // 1. 23:30 管理员登录并建景点。
        moveTo(T_2330);
        String admin = login("/admin/auth/login", ADMIN_USERNAME, ADMIN_PASSWORD);
        Call attraction = postJson("/admin/attractions", admin, body(
                "requestId", "m31-attraction",
                "code", ATTRACTION,
                "name", "M3.1 跨日验收景区",
                "region", "测试省跨日市",
                "description", "M3.1 跨日验收夹具",
                "openingHours", "08:00-18:00",
                "notice", "M3.1 跨日验收公告",
                "refundRule", REFUND_RULE));
        assertCall(attraction, 201, null);

        // 2. 23:31 建场：6 张、D2 10:00-11:00、09:55 截售。
        moveTo(T_2331);
        Call session = postJson("/admin/sessions", admin, body(
                "requestId", "m31-session",
                "sessionCode", SESSION,
                "attractionCode", ATTRACTION,
                "startsAt", "2026-12-21T10:00:00+08:00",
                "endsAt", "2026-12-21T11:00:00+08:00",
                "salesCutoffAt", "2026-12-21T09:55:00+08:00",
                "capacity", 6,
                "reason", "M3.1 跨日验收建场"));
        assertCall(session, 201, null);
        sessionId = idOfSession();
        assertBalance(6, 6, 0, 0, "建场");

        // 3. 23:32 建两种票并各自设置结构化退票策略。
        moveTo(T_2332);
        assertCall(createTicketType(admin, "ADULT", "普通票", 8000, "m31-type-adult"), 201, null);
        assertCall(refundPolicy(admin, "ADULT", "m31-policy-adult"), 200, null);
        assertCall(createTicketType(admin, "STUDENT", "学生票", 5000, "m31-type-student"), 201, null);
        assertCall(refundPolicy(admin, "STUDENT", "m31-policy-student"), 200, null);

        // 4. 23:40 建只授权 M31A 的核销员。
        moveTo(T_2340);
        Call checker = postJson("/admin/checkers", admin, body(
                "requestId", "m31-checker",
                "username", CHECKER,
                "password", CHECKER_PASSWORD,
                "attractionCodes", List.of(ATTRACTION)));
        assertCall(checker, 201, null);

        // 5. 23:45:00 A 登录下单 2 张普通票。
        moveTo(T_2345);
        registerTourist(TOURIST_A);
        String a = login("/auth/login", TOURIST_A, TOURIST_PASSWORD);
        String orderA = orderNo(createOrder(a, "m31-a-order", "ADULT", 2, 201));
        assertBalance(6, 4, 2, 0, "A 下单");

        // 6. 23:45:10 A 支付 16000。
        moveTo(T_2345_10);
        Call paidA = pay(a, orderA, "m31-a-pay", 16000, 200);
        String paymentA = paidA.body().path("payment").path("paymentNo").asText();
        assertThat(paidA.body().path("tickets").size()).isEqualTo(2);
        assertBalance(6, 4, 0, 2, "A 支付");

        // 7. 23:54:00 B 下单 2 张学生票，到期 D2 00:09。
        moveTo(T_2354);
        registerTourist(TOURIST_B);
        String b = login("/auth/login", TOURIST_B, TOURIST_PASSWORD);
        Call orderBCall = createOrder(b, "m31-b-order", "STUDENT", 2, 201);
        String orderB = orderNo(orderBCall);
        assertThat(OffsetDateTime.parse(orderBCall.body().path("payDeadlineAt").asText()).toInstant())
                .as("B 支付截止必须是 D2 00:09 北京时间")
                .isEqualTo(at("2026-12-21T00:09:00"));
        assertBalance(6, 2, 2, 2, "B 下单");

        // 8. 23:58:00 调额至 3 被拒，零增量。
        moveTo(T_2358);
        String beforeRejectedAdjust = fingerprint();
        Call rejectedAdjust = adjust(admin, 3, "m31-adj-1");
        assertCall(rejectedAdjust, 409, "QUOTA_BELOW_COMMITTED");
        assertThat(fingerprint()).as("调额被拒不得产生任何写入").isEqualTo(beforeRejectedAdjust);
        assertThat(quotaEventCount()).isEqualTo(4);
        assertBalance(6, 2, 2, 2, "调额被拒后");

        // 9. 23:58:30 调额至 5，D1 收盘 1/2/2。
        moveTo(T_2358_30);
        Call adjusted = adjust(admin, 5, "m31-adj-2");
        assertCall(adjusted, 200, null);
        assertBalance(5, 1, 2, 2, "D1 收盘");
        assertThat(quotaEventCount()).isEqualTo(5);

        // ---------- D2 ----------
        // 10. 00:08:00 B 支付 10000。
        moveTo(T_0008);
        Call paidB = pay(b, orderB, "m31-b-pay", 10000, 200);
        String paymentB = paidB.body().path("payment").path("paymentNo").asText();
        List<String> bTickets = ticketCodes(paidB.body());
        assertThat(bTickets).hasSize(2);
        assertBalance(5, 1, 0, 4, "B 支付");

        // 11. 00:08:00 同标识同内容重放：200，无新支付/票。
        String beforePayReplay = fingerprint();
        Call replayPay = pay(b, orderB, "m31-b-pay", 10000, 200);
        assertThat(replayPay.body().path("payment").path("paymentNo").asText()).isEqualTo(paymentB);
        assertThat(replayPay.body().path("tickets").size()).isEqualTo(2);
        assertThat(fingerprint()).as("支付重放不得新增支付或电子票").isEqualTo(beforePayReplay);
        assertThat(paymentCount()).isEqualTo(2);

        // 12. 09:30:00 A 重新登录并申请整单退票。
        moveTo(T_0930);
        a = login("/auth/login", TOURIST_A, TOURIST_PASSWORD);
        Call applied = postJson("/orders/" + orderA + "/refund-applications", a, body(
                "requestId", "m31-a-apply"));
        assertCall(applied, 201, null);
        String refundNo = applied.body().path("refundNo").asText();
        assertThat(refundNo).startsWith("RA-");
        assertThat(applied.body().path("orderStatus").asText()).isEqualTo("REFUND_REVIEWING");
        assertThat(orderStatus(orderA)).isEqualTo("REFUND_REVIEWING");
        assertBalance(5, 1, 0, 4, "A 申请退票（sold 不变）");

        // 13. 09:30:30 管理员重新登录并批准。
        moveTo(T_0930_30);
        admin = login("/admin/auth/login", ADMIN_USERNAME, ADMIN_PASSWORD);
        Call approved = postJson("/admin/refund-applications/" + refundNo + "/approval", admin, body(
                "requestId", "m31-a-approve"));
        assertCall(approved, 202, null);
        assertThat(orderStatus(orderA)).isEqualTo("REFUNDING");

        // 14. 09:31:00 退款扫描成功：REFUNDED、两票 VOID、回补 16000。
        moveTo(T_0931);
        refundScanner.scanOnce();
        assertThat(orderStatus(orderA)).isEqualTo("REFUNDED");
        assertThat(ticketStatuses(orderA)).containsExactly("VOID", "VOID");
        assertBalance(5, 3, 0, 2, "A 退款成功");
        assertThat(count("SELECT COUNT(*) FROM refund_transactions x JOIN ticket_orders o ON o.id = x.order_id"
                + " WHERE o.order_no = :no", "no", orderA)).isEqualTo(1);
        String refundTxnNo = jdbc.sql("SELECT x.refund_no FROM refund_transactions x"
                + " JOIN ticket_orders o ON o.id = x.order_id WHERE o.order_no = :no")
                .param("no", orderA).query(String.class).single();

        // 15. 09:54:00 C 登录下单 1 张普通票，09:55 到期。
        moveTo(T_0954);
        registerTourist(TOURIST_C);
        String c = login("/auth/login", TOURIST_C, TOURIST_PASSWORD);
        Call orderCCall = createOrder(c, "m31-c-order", "ADULT", 1, 201);
        String orderC = orderNo(orderCCall);
        assertThat(OffsetDateTime.parse(orderCCall.body().path("payDeadlineAt").asText()).toInstant())
                .isEqualTo(T_0955);
        assertBalance(5, 2, 1, 2, "C 下单");

        // 16. 09:55:00 新下单被拒，零增量。
        moveTo(T_0955);
        String beforeSalesClosed = fingerprint();
        Call salesClosed = createOrder(c, "m31-x-order", "ADULT", 1, 409);
        assertCall(salesClosed, 409, "SALES_CLOSED");
        assertThat(fingerprint()).as("停售后的下单不得产生任何写入").isEqualTo(beforeSalesClosed);

        // 17. 09:55:00 C 支付被拒，零增量。
        String beforeExpiredPay = fingerprint();
        Call expiredPay = pay(c, orderC, "m31-c-pay", 8000, 409);
        assertCall(expiredPay, 409, "PAYMENT_EXPIRED");
        assertThat(fingerprint()).as("逾期支付不得产生任何写入").isEqualTo(beforeExpiredPay);

        // 18. 09:55:01 关单扫描：C CLOSED，预留只释放一次。
        moveTo(T_0955_01);
        closeScanner.scanOnce();
        assertThat(orderStatus(orderC)).isEqualTo("CLOSED");
        assertBalance(5, 3, 0, 2, "C 关单");
        assertThat(closedEventCount(orderC)).isEqualTo(1);

        // 19. 09:59:59 核销 B1 被拒（实际码 SESSION_NOT_STARTED），零写入。
        String b1 = bTickets.get(0);
        String b2 = bTickets.get(1);
        moveTo(T_0959_59);
        String checkerToken = login("/checker/auth/login", CHECKER, CHECKER_PASSWORD);
        String beforeEarly = fingerprint();
        Call early = confirm(checkerToken, b1, "m31-v-b1-a");
        assertCall(early, 409, "SESSION_NOT_STARTED");
        assertThat(ticketStatusOf(orderB, b1)).isEqualTo("UNUSED");
        assertThat(fingerprint()).as("开场前核销不得写入").isEqualTo(beforeEarly);

        // 20. 10:00:00 同标识再提交成功。
        moveTo(T_1000);
        Call used = confirm(checkerToken, b1, "m31-v-b1-a");
        assertCall(used, 201, null);
        String redemptionNo = used.body().path("redemptionNo").asText();
        assertThat(used.body().path("usedCount").asInt()).isEqualTo(1);
        assertThat(used.body().path("ticketCount").asInt()).isEqualTo(2);
        assertThat(ticketStatusOf(orderB, b1)).isEqualTo("USED");
        assertThat(redemptionCount()).isEqualTo(1);
        assertBalance(5, 3, 0, 2, "核销不改票额");

        // 21. 10:00:30 同标识重放：200 replayed，核销行仍 1。
        moveTo(T_1000_30);
        String beforeReplay = fingerprint();
        Call redeemedReplay = confirm(checkerToken, b1, "m31-v-b1-a");
        assertCall(redeemedReplay, 200, null);
        assertThat(redeemedReplay.body().path("replayed").asBoolean()).isTrue();
        assertThat(redeemedReplay.body().path("redemptionNo").asText()).isEqualTo(redemptionNo);
        assertThat(redemptionCount()).isEqualTo(1);
        assertThat(fingerprint()).as("核销重放不得新增任何行").isEqualTo(beforeReplay);

        // 22. 10:00:40 新标识扫同一票 → TICKET_ALREADY_USED，零增量。
        moveTo(T_1000_40);
        String beforeUsedAgain = fingerprint();
        assertCall(confirm(checkerToken, b1, "m31-v-b1-b"), 409, "TICKET_ALREADY_USED");
        assertThat(fingerprint()).as("重复核销同一票不得写入").isEqualTo(beforeUsedAgain);

        // 23. 11:00:00 核销 B2 → SESSION_ENDED；D2 收盘 3/0/2。
        moveTo(T_1100);
        String beforeEnded = fingerprint();
        assertCall(confirm(checkerToken, b2, "m31-v-b2-a"), 409, "SESSION_ENDED");
        assertThat(fingerprint()).as("场次结束后核销不得写入").isEqualTo(beforeEnded);
        assertBalance(5, 3, 0, 2, "D2 收盘");

        // ---------- 硬条件逐条核对 ----------
        assertQuotaEventLedger(orderA, orderB, orderC);
        assertOrdersAndTickets(orderA, orderB, orderC, paymentA, paymentB, refundNo, refundTxnNo);
        assertTransitionLedger(orderA, orderB, orderC);
        assertTransactionDay("D1", D1_START, D2_START, 16000, 0, 16000, 2, 1, 2, 0, 0);
        assertTransactionDay("D2", D2_START, D3_START, 10000, 16000, -6000, 1, 1, 2, 2, 1);
        assertPlayDay();
        assertAsOf("D1", D2_START, 5, 1, 2, 2, 2,
                orderA + ":PAID," + orderB + ":PENDING_PAYMENT", 2, 0, 0, 2, 0);
        assertAsOf("D2", D3_START, 5, 3, 0, 2, 3,
                orderA + ":REFUNDED," + orderB + ":PAID," + orderC + ":CLOSED", 4, 2, 1, 1, 1);

        // The same hand-calculated fixture must agree with the new administrator API.
        moveTo(D3_START.plusSeconds(1));
        String reportAdmin = login("/admin/auth/login", ADMIN_USERNAME, ADMIN_PASSWORD);
        Call d1Trade = report(reportAdmin, "TRADE", "2026-12-20", ATTRACTION, SESSION);
        Call d2Trade = report(reportAdmin, "TRADE", "2026-12-21", ATTRACTION, SESSION);
        Call play = report(reportAdmin, "VISIT", "2026-12-21", ATTRACTION, SESSION);
        Call d1Close = postJson("/admin/reports/close", reportAdmin, body(
                "date", "2026-12-20", "attractionCode", ATTRACTION, "sessionCode", SESSION));
        Call d2Close = postJson("/admin/reports/close", reportAdmin, body(
                "date", "2026-12-21", "attractionCode", ATTRACTION, "sessionCode", SESSION));
        for (Call response : List.of(d1Trade, d2Trade, play, d1Close, d2Close)) {
            assertCall(response, 200, null);
        }
        assertReportMetrics(d1Trade, "paidFen", 16000, "refundFen", 0, "orderCount", 2, "paymentCount", 1);
        assertReportMetrics(d2Trade, "paidFen", 10000, "refundFen", 16000, "netFen", -6000,
                "paymentCount", 1, "orderCount", 1, "voided", 2, "redeemed", 1);
        assertReportMetrics(play, "paidFen", 26000, "refundFen", 16000, "netFen", 10000,
                "issued", 4, "redeemed", 1, "expiredUnused", 1);
        assertReportMetrics(d1Close, "available", 1, "reserved", 2, "sold", 2, "unused", 2);
        assertReportMetrics(d2Close, "available", 3, "reserved", 0, "sold", 2, "redeemed", 1, "expiredUnused", 1);
        assertThat(d1Close.body().path("closeStatus").asText()).isEqualTo("CONFIRMED");
        assertThat(d2Close.body().path("recorded").path("summary")).isEqualTo(d2Close.body().path("summary"));
        assertThat(d2Trade.body().path("details").findValuesAsText("reference")).contains(refundTxnNo, redemptionNo);
        assertThat(d2Trade.body().path("details").findValuesAsText("orderNo")).contains(orderA, orderB, orderC);
        assertCall(report(login("/auth/login", TOURIST_A, TOURIST_PASSWORD), "TRADE", "2026-12-21", ATTRACTION, SESSION),
                403, "FORBIDDEN");
        assertCall(report(reportAdmin, "TRADE", "2026-02-30", ATTRACTION, SESSION), 400, "INVALID_INPUT");
        Call empty = report(reportAdmin, "VISIT", "2026-12-25", ATTRACTION, SESSION);
        assertCall(empty, 200, null);
        assertThat(empty.body().path("hasData").asBoolean()).isFalse();
        System.out.println("M32 REPORTS " + json.writeValueAsString(Map.of(
                "d1Trade", d1Trade.body(), "d2Trade", d2Trade.body(), "visit", play.body(),
                "d1Close", d1Close.body(), "d2Close", d2Close.body())));

        // ---------- 供报告使用的业务编号 ----------
        List<String> aTickets = jdbc.sql("SELECT t.ticket_code FROM electronic_tickets t"
                + " JOIN ticket_orders o ON o.id = t.order_id WHERE o.order_no = :no ORDER BY t.ordinal")
                .param("no", orderA).query(String.class).list();
        Map<String, Object> ledger = new LinkedHashMap<>();
        ledger.put("businessDates", List.of("2026-12-20", "2026-12-21"));
        ledger.put("sessionCode", SESSION);
        ledger.put("orderA", orderA);
        ledger.put("orderB", orderB);
        ledger.put("orderC", orderC);
        ledger.put("paymentA", paymentA);
        ledger.put("paymentB", paymentB);
        ledger.put("refundNo", refundNo);
        ledger.put("refundTxnNo", refundTxnNo);
        ledger.put("redemptionNo", redemptionNo);
        ledger.put("ticketA", aTickets);
        ledger.put("ticketB", bTickets);
        System.out.println("M31 LEDGER " + json.writeValueAsString(ledger));
        System.out.println("M31 QUOTA EVENTS " + quotaEventLine());
    }

    // ---------- 断言：票额事件账簿 ----------

    private void assertQuotaEventLedger(String orderA, String orderB, String orderC) {
        List<QuotaEvent> events = quotaEvents();
        assertThat(events).as("票额事件恰 9 条").hasSize(9);
        String[] kinds = {"CREATED", "ORDER_RESERVED", "ORDER_PAID", "ORDER_RESERVED", "CAPACITY_ADJUSTED",
                "ORDER_PAID", "ORDER_REFUNDED", "ORDER_RESERVED", "ORDER_CLOSED"};
        int[][] balances = {{6, 6, 0, 0}, {6, 4, 2, 0}, {6, 4, 0, 2}, {6, 2, 2, 2}, {5, 1, 2, 2},
                {5, 1, 0, 4}, {5, 3, 0, 2}, {5, 2, 1, 2}, {5, 3, 0, 2}};
        String[] orderNos = {null, orderA, orderA, orderB, null, orderB, orderA, orderC, orderC};
        String[] occurred = {"2026-12-20T15:31:00", "2026-12-20T15:45:00", "2026-12-20T15:45:10",
                "2026-12-20T15:54:00", "2026-12-20T15:58:30", "2026-12-20T16:08:00",
                "2026-12-21T01:31:00", "2026-12-21T01:54:00", "2026-12-21T01:55:01"};
        for (int index = 0; index < events.size(); index++) {
            QuotaEvent event = events.get(index);
            String label = "票额事件第 " + (index + 1) + " 条";
            assertThat(event.kind()).as(label + " 类型").isEqualTo(kinds[index]);
            assertThat(new int[]{event.capacity(), event.available(), event.reserved(), event.sold()})
                    .as(label + " 余额（上限/可用/预留/已售）").containsExactly(balances[index]);
            assertThat(event.orderNo()).as(label + " 关联订单").isEqualTo(orderNos[index]);
            assertThat(event.occurredAt()).as(label + " 业务时刻").isEqualTo(LocalDateTime.parse(occurred[index]));
        }
        assertThat(events).filteredOn(event -> "CAPACITY_ADJUSTED".equals(event.kind()))
                .singleElement().satisfies(event -> {
                    assertThat(event.reason()).isNotBlank();
                    assertThat(event.actorRef()).isEqualTo("account:" + adminId());
                });
    }

    // ---------- 断言：订单、支付、退款与电子票 ----------

    private void assertOrdersAndTickets(String orderA, String orderB, String orderC,
                                        String paymentA, String paymentB, String refundNo, String refundTxnNo) {
        OrderRow a = orderRow(orderA);
        assertThat(a.status()).isEqualTo("REFUNDED");
        assertThat(a.totalPriceFen()).isEqualTo(16000);
        assertThat(a.paymentNo()).isEqualTo(paymentA);
        assertThat(a.paymentFen()).isEqualTo(16000);
        assertThat(a.refundFen()).isEqualTo(16000);
        assertThat(a.refundTxnNo()).isEqualTo(refundTxnNo);
        assertThat(a.refundRequestNo()).isEqualTo(refundNo);
        assertThat(a.refundRequestStatus()).isEqualTo("SUCCEEDED");
        assertThat(a.refundProcessingState()).isEqualTo("SETTLED");
        assertThat(a.refundAttemptNo()).isEqualTo(1);
        assertThat(ticketStatuses(orderA)).containsExactly("VOID", "VOID");
        assertThat(a.refundedAt()).isEqualTo(LocalDateTime.parse("2026-12-21T01:31:00"));
        assertThat(a.paidAt()).isEqualTo(LocalDateTime.parse("2026-12-20T15:45:10"));

        OrderRow b = orderRow(orderB);
        assertThat(b.status()).isEqualTo("PAID");
        assertThat(b.totalPriceFen()).isEqualTo(10000);
        assertThat(b.paymentNo()).isEqualTo(paymentB);
        assertThat(b.paymentFen()).isEqualTo(10000);
        assertThat(b.refundTxnNo()).isNull();
        assertThat(ticketStatuses(orderB)).containsExactly("USED", "UNUSED");
        assertThat(b.paidAt()).isEqualTo(LocalDateTime.parse("2026-12-20T16:08:00"));

        OrderRow c = orderRow(orderC);
        assertThat(c.status()).isEqualTo("CLOSED");
        assertThat(c.closeReason()).isEqualTo("PAYMENT_TIMEOUT");
        assertThat(c.closedAt()).isEqualTo(LocalDateTime.parse("2026-12-21T01:55:01"));
        assertThat(c.paymentNo()).isNull();
        assertThat(c.refundTxnNo()).isNull();
        assertThat(ticketsOf(orderC)).isEmpty();
    }

    // ---------- 断言：订单状态转换流水 ----------

    private void assertTransitionLedger(String orderA, String orderB, String orderC) {
        List<TransitionRow> rows = jdbc.sql("""
                SELECT t.order_id, o.order_no, t.seq_no, t.event_kind, t.from_status, t.to_status,
                       t.occurred_at_utc, t.actor_ref, t.request_id, t.source_ref
                FROM order_state_transitions t JOIN ticket_orders o ON o.id = t.order_id
                WHERE o.session_id = :sid ORDER BY t.order_id, t.seq_no
                """).param("sid", sessionId)
                .query((rs, index) -> new TransitionRow(rs.getLong("order_id"), rs.getString("order_no"),
                        rs.getInt("seq_no"), rs.getString("event_kind"), rs.getString("from_status"),
                        rs.getString("to_status"), rs.getObject("occurred_at_utc", LocalDateTime.class),
                        rs.getString("actor_ref"), rs.getString("request_id"), rs.getString("source_ref")))
                .list();
        assertThat(rows).as("订单状态转换共 9 条（A5/B2/C2）").hasSize(9);

        List<TransitionRow> a = rows.stream().filter(row -> row.orderNo().equals(orderA)).toList();
        List<TransitionRow> b = rows.stream().filter(row -> row.orderNo().equals(orderB)).toList();
        List<TransitionRow> c = rows.stream().filter(row -> row.orderNo().equals(orderC)).toList();
        assertThat(a).hasSize(5);
        assertThat(b).hasSize(2);
        assertThat(c).hasSize(2);

        assertTransitions(a, orderA, List.of("ORDER_CREATED", "PAYMENT_SUCCEEDED", "REFUND_REVIEW_STARTED",
                "REFUND_APPROVED", "REFUND_SUCCEEDED"));
        assertTransitions(b, orderB, List.of("ORDER_CREATED", "PAYMENT_SUCCEEDED"));
        assertTransitions(c, orderC, List.of("ORDER_CREATED", "ORDER_TIMEOUT_CLOSED"));

        assertTransitionShape(a.get(0), null, "PENDING_PAYMENT");
        assertTransitionShape(a.get(1), "PENDING_PAYMENT", "PAID");
        assertTransitionShape(a.get(2), "PAID", "REFUND_REVIEWING");
        assertTransitionShape(a.get(3), "REFUND_REVIEWING", "REFUNDING");
        assertTransitionShape(a.get(4), "REFUNDING", "REFUNDED");
        assertTransitionShape(c.get(1), "PENDING_PAYMENT", "CLOSED");
        assertThat(c.get(1).actorRef()).isEqualTo("system:close-scan");
        assertThat(c.get(1).requestId()).isNull();

        // occurred_at_utc 必须与对应业务列完全相等（同一 Clock 取值，不二次取时）。
        int mismatches = jdbc.sql("""
                SELECT COUNT(*)
                FROM order_state_transitions t
                JOIN ticket_orders o ON o.id = t.order_id
                LEFT JOIN mock_payments p ON p.order_id = o.id
                LEFT JOIN refund_requests r ON r.order_id = o.id
                LEFT JOIN refund_transactions x ON x.order_id = o.id
                WHERE o.session_id = :sid AND (
                    (t.event_kind = 'ORDER_CREATED' AND t.occurred_at_utc <> o.created_at_utc)
                    OR (t.event_kind = 'PAYMENT_SUCCEEDED'
                        AND (p.paid_at_utc IS NULL OR t.occurred_at_utc <> p.paid_at_utc))
                    OR (t.event_kind = 'ORDER_TIMEOUT_CLOSED'
                        AND (o.closed_at_utc IS NULL OR t.occurred_at_utc <> o.closed_at_utc))
                    OR (t.event_kind = 'REFUND_REVIEW_STARTED'
                        AND (r.applied_at_utc IS NULL OR t.occurred_at_utc <> r.applied_at_utc))
                    OR (t.event_kind = 'REFUND_APPROVED'
                        AND (r.reviewed_at_utc IS NULL OR t.occurred_at_utc <> r.reviewed_at_utc))
                    OR (t.event_kind = 'REFUND_SUCCEEDED'
                        AND (x.refunded_at_utc IS NULL OR t.occurred_at_utc <> x.refunded_at_utc))
                    OR (t.event_kind = 'REFUND_FAILED_RESTORED'
                        AND (r.last_attempt_at_utc IS NULL OR t.occurred_at_utc <> r.last_attempt_at_utc))
                )
                """).param("sid", sessionId).query(Integer.class).single();
        assertThat(mismatches).as("转换流水的业务时刻必须与对应业务列完全相等").isZero();
    }

    private void assertTransitions(List<TransitionRow> rows, String orderNo, List<String> kinds) {
        assertThat(rows.stream().map(TransitionRow::kind).toList())
                .as(orderNo + " 转换顺序").containsExactlyElementsOf(kinds);
        assertThat(rows.stream().map(TransitionRow::seqNo).toList())
                .as(orderNo + " seq 必须从 1 连续").containsExactlyElementsOf(
                        java.util.stream.IntStream.rangeClosed(1, kinds.size()).boxed().toList());
    }

    private void assertTransitionShape(TransitionRow row, String from, String to) {
        assertThat(row.fromStatus()).isEqualTo(from);
        assertThat(row.toStatus()).isEqualTo(to);
        assertThat(row.occurredAt()).isNotNull();
        assertThat(row.actorRef()).isNotBlank();
    }

    // ---------- 断言：三种日期口径 ----------

    private void assertTransactionDay(String label, Instant from, Instant to, long paidFen, long refundFen,
                                      long netFen, int orders, int payments, int issued, int refundTickets,
                                      int redemptions) {
        TxnSummary summary = transactionSummary(from, to);
        assertThat(summary.paidFen()).as(label + " 支付额").isEqualTo(paidFen);
        assertThat(summary.refundFen()).as(label + " 退款额").isEqualTo(refundFen);
        assertThat(summary.paidFen() - summary.refundFen()).as(label + " 净额").isEqualTo(netFen);
        assertThat(summary.orders()).as(label + " 下单数").isEqualTo(orders);
        assertThat(summary.payments()).as(label + " 支付笔数").isEqualTo(payments);
        assertThat(summary.issued()).as(label + " 出票数").isEqualTo(issued);
        assertThat(summary.refundTickets()).as(label + " 退款票数").isEqualTo(refundTickets);
        assertThat(summary.redemptions()).as(label + " 核销数").isEqualTo(redemptions);
    }

    private void assertPlayDay() {
        PlaySummary summary = playSummary();
        assertThat(summary.paidFen()).as("游玩日累计收款").isEqualTo(26000);
        assertThat(summary.refundFen()).as("游玩日累计退款").isEqualTo(16000);
        assertThat(summary.paidFen() - summary.refundFen()).as("游玩日净额").isEqualTo(10000);
        assertThat(summary.issued()).as("游玩日出票").isEqualTo(4);
        assertThat(summary.voided()).as("游玩日作废").isEqualTo(2);
        assertThat(summary.sold()).as("游玩日已售").isEqualTo(2);
        assertThat(summary.redemptions()).as("游玩日核销").isEqualTo(1);
        assertThat(summary.expiredUnused()).as("游玩日到期未用").isEqualTo(1);
        assertThat(summary.issued() - summary.voided()).as("累计出票=退款作废+已售").isEqualTo(summary.sold());
        assertThat(summary.sold()).as("已售=已核销+未核销且未作废")
                .isEqualTo(summary.redemptions() + (summary.issued() - summary.voided() - summary.redemptions()));
    }

    private void assertAsOf(String label, Instant cutoff, int capacity, int available, int reserved, int sold,
                            int orderCount, String statuses, int issued, int voided, int redeemed,
                            int unused, int expiredUnused) {
        AsOfSummary summary = asOf(cutoff);
        assertThat(summary.capacity()).as(label + " 上限").isEqualTo(capacity);
        assertThat(summary.available()).as(label + " 可用").isEqualTo(available);
        assertThat(summary.reserved()).as(label + " 预留").isEqualTo(reserved);
        assertThat(summary.sold()).as(label + " 已售").isEqualTo(sold);
        assertThat(summary.orderCount()).as(label + " 订单数").isEqualTo(orderCount);
        assertThat(summary.orderStatuses()).as(label + " 订单状态").isEqualTo(statuses);
        assertThat(summary.issued()).as(label + " 已出票").isEqualTo(issued);
        assertThat(summary.voided()).as(label + " 已作废").isEqualTo(voided);
        assertThat(summary.redeemed()).as(label + " 已核销").isEqualTo(redeemed);
        assertThat(summary.issued() - summary.voided() - summary.redeemed())
                .as(label + " 未使用").isEqualTo(unused);
        assertThat(summary.expiredUnused()).as(label + " 到期未用").isEqualTo(expiredUnused);
    }

    // ---------- 查询：汇总 ----------

    private TxnSummary transactionSummary(Instant from, Instant to) {
        return jdbc.sql("""
                SELECT
                  (SELECT COALESCE(SUM(p.amount_fen), 0) FROM mock_payments p
                     JOIN ticket_orders o ON o.id = p.order_id
                     WHERE o.session_id = :sid AND p.paid_at_utc >= :from AND p.paid_at_utc < :to) paid_fen,
                  (SELECT COALESCE(SUM(x.amount_fen), 0) FROM refund_transactions x
                     JOIN ticket_orders o ON o.id = x.order_id
                     WHERE o.session_id = :sid AND x.refunded_at_utc >= :from AND x.refunded_at_utc < :to) refund_fen,
                  (SELECT COUNT(*) FROM ticket_orders o
                     WHERE o.session_id = :sid AND o.created_at_utc >= :from AND o.created_at_utc < :to) orders,
                  (SELECT COUNT(*) FROM mock_payments p JOIN ticket_orders o ON o.id = p.order_id
                     WHERE o.session_id = :sid AND p.paid_at_utc >= :from AND p.paid_at_utc < :to) payments,
                  (SELECT COUNT(*) FROM electronic_tickets t JOIN ticket_orders o ON o.id = t.order_id
                     WHERE o.session_id = :sid AND t.issued_at_utc >= :from AND t.issued_at_utc < :to) issued,
                  (SELECT COALESCE(SUM(x.ticket_count), 0) FROM refund_transactions x
                     JOIN ticket_orders o ON o.id = x.order_id
                     WHERE o.session_id = :sid AND x.refunded_at_utc >= :from AND x.refunded_at_utc < :to)
                     refund_tickets,
                  (SELECT COUNT(*) FROM ticket_redemptions r
                     JOIN electronic_tickets t ON t.id = r.ticket_id
                     JOIN ticket_orders o ON o.id = t.order_id
                     WHERE o.session_id = :sid AND r.redeemed_at_utc >= :from AND r.redeemed_at_utc < :to)
                     redemptions
                """).param("sid", sessionId).param("from", utc(from)).param("to", utc(to))
                .query((rs, index) -> new TxnSummary(rs.getLong("paid_fen"), rs.getLong("refund_fen"),
                        rs.getInt("orders"), rs.getInt("payments"), rs.getInt("issued"),
                        rs.getInt("refund_tickets"), rs.getInt("redemptions")))
                .single();
    }

    private PlaySummary playSummary() {
        return jdbc.sql("""
                SELECT
                  (SELECT COALESCE(SUM(p.amount_fen), 0) FROM mock_payments p
                     JOIN ticket_orders o ON o.id = p.order_id WHERE o.session_id = :sid) paid_fen,
                  (SELECT COALESCE(SUM(x.amount_fen), 0) FROM refund_transactions x
                     JOIN ticket_orders o ON o.id = x.order_id WHERE o.session_id = :sid) refund_fen,
                  (SELECT COUNT(*) FROM electronic_tickets t JOIN ticket_orders o ON o.id = t.order_id
                     WHERE o.session_id = :sid) issued,
                  (SELECT COALESCE(SUM(x.ticket_count), 0) FROM refund_transactions x
                     JOIN ticket_orders o ON o.id = x.order_id WHERE o.session_id = :sid) voided,
                  (SELECT COUNT(*) FROM ticket_redemptions r
                     JOIN electronic_tickets t ON t.id = r.ticket_id
                     JOIN ticket_orders o ON o.id = t.order_id WHERE o.session_id = :sid) redemptions,
                  (SELECT COUNT(*) FROM electronic_tickets t JOIN ticket_orders o ON o.id = t.order_id
                     WHERE o.session_id = :sid AND t.status = 'UNUSED' AND o.ends_at <= :asOfBeijing
                     AND t.issued_at_utc < :asOf) expired_unused,
                  s.capacity, s.available_count, s.reserved_count, s.sold_count
                FROM visit_sessions s WHERE s.id = :sid
                """).param("sid", sessionId).param("asOfBeijing", beijing(T_1100)).param("asOf", utc(T_1100))
                .query((rs, index) -> new PlaySummary(rs.getLong("paid_fen"), rs.getLong("refund_fen"),
                        rs.getInt("issued"), rs.getInt("voided"), rs.getInt("redemptions"),
                        rs.getInt("expired_unused"), rs.getInt("capacity"), rs.getInt("available_count"),
                        rs.getInt("reserved_count"), rs.getInt("sold_count")))
                .single();
    }

    private AsOfSummary asOf(Instant cutoff) {
        String statuses = jdbc.sql("""
                SELECT GROUP_CONCAT(CONCAT(order_no, ':', status) ORDER BY id)
                FROM (
                    SELECT o.id, o.order_no,
                           COALESCE((SELECT t.to_status FROM order_state_transitions t
                                     WHERE t.order_id = o.id AND t.occurred_at_utc < :cutoff
                                     ORDER BY t.occurred_at_utc DESC, t.seq_no DESC LIMIT 1), o.status) status
                    FROM ticket_orders o WHERE o.session_id = :sid AND o.created_at_utc < :cutoff
                ) derived
                """).param("sid", sessionId).param("cutoff", utc(cutoff)).query(String.class).single();
        return jdbc.sql("""
                SELECT
                  (SELECT capacity FROM session_quota_events WHERE session_id = :sid
                     AND occurred_at_utc < :cutoff ORDER BY occurred_at_utc DESC, id DESC LIMIT 1) capacity,
                  (SELECT reserved_count FROM session_quota_events WHERE session_id = :sid
                     AND occurred_at_utc < :cutoff ORDER BY occurred_at_utc DESC, id DESC LIMIT 1) reserved,
                  (SELECT sold_count FROM session_quota_events WHERE session_id = :sid
                     AND occurred_at_utc < :cutoff ORDER BY occurred_at_utc DESC, id DESC LIMIT 1) sold,
                  (SELECT COUNT(*) FROM ticket_orders o
                     WHERE o.session_id = :sid AND o.created_at_utc < :cutoff) order_count,
                  (SELECT COUNT(*) FROM electronic_tickets t JOIN ticket_orders o ON o.id = t.order_id
                     WHERE o.session_id = :sid AND t.issued_at_utc < :cutoff) issued,
                  (SELECT COALESCE(SUM(x.ticket_count), 0) FROM refund_transactions x
                     JOIN ticket_orders o ON o.id = x.order_id
                     WHERE o.session_id = :sid AND x.refunded_at_utc < :cutoff) voided,
                  (SELECT COUNT(*) FROM ticket_redemptions r
                     JOIN electronic_tickets t ON t.id = r.ticket_id
                     JOIN ticket_orders o ON o.id = t.order_id
                     WHERE o.session_id = :sid AND r.redeemed_at_utc < :cutoff) redeemed,
                  (SELECT COUNT(*) FROM electronic_tickets t JOIN ticket_orders o ON o.id = t.order_id
                     WHERE o.session_id = :sid AND t.issued_at_utc < :cutoff
                       AND o.ends_at <= :cutoffBeijing
                       AND NOT EXISTS (SELECT 1 FROM refund_transactions x
                                       WHERE x.order_id = o.id AND x.refunded_at_utc < :cutoff)
                       AND NOT EXISTS (SELECT 1 FROM ticket_redemptions r
                                       WHERE r.ticket_id = t.id AND r.redeemed_at_utc < :cutoff)) expired_unused
                """).param("sid", sessionId).param("cutoff", utc(cutoff))
                .param("cutoffBeijing", beijing(cutoff))
                .query((rs, index) -> new AsOfSummary(rs.getInt("capacity"),
                        rs.getInt("capacity") - rs.getInt("reserved") - rs.getInt("sold"),
                        rs.getInt("reserved"), rs.getInt("sold"), rs.getInt("order_count"), statuses,
                        rs.getInt("issued"), rs.getInt("voided"), rs.getInt("redeemed"),
                        rs.getInt("expired_unused")))
                .single();
    }

    // ---------- 查询：夹具事实 ----------

    private List<QuotaEvent> quotaEvents() {
        return jdbc.sql("""
                SELECT e.event_kind, e.capacity, e.reserved_count, e.sold_count,
                       o.order_no, e.actor_ref, e.reason, e.occurred_at_utc
                FROM session_quota_events e LEFT JOIN ticket_orders o ON o.id = e.order_id
                WHERE e.session_id = :sid ORDER BY e.occurred_at_utc, e.id
                """).param("sid", sessionId)
                .query((rs, index) -> new QuotaEvent(rs.getString("event_kind"), rs.getInt("capacity"),
                        rs.getInt("capacity") - rs.getInt("reserved_count") - rs.getInt("sold_count"),
                        rs.getInt("reserved_count"), rs.getInt("sold_count"), rs.getString("order_no"),
                        rs.getString("actor_ref"), rs.getString("reason"),
                        rs.getObject("occurred_at_utc", LocalDateTime.class)))
                .list();
    }

    private String quotaEventLine() {
        return quotaEvents().stream()
                .map(event -> event.kind() + "[" + event.capacity() + "/" + event.available() + "/"
                        + event.reserved() + "/" + event.sold() + "/" + event.orderNo() + "]")
                .toList().toString();
    }

    private OrderRow orderRow(String orderNo) {
        return jdbc.sql("""
                SELECT o.order_no, o.status, o.total_price_fen, o.created_at_utc, o.pay_deadline_at_utc,
                       o.closed_at_utc, o.close_reason, o.refunded_at_utc,
                       p.payment_no, p.amount_fen AS payment_fen, p.paid_at_utc,
                       x.refund_no AS refund_txn_no, x.amount_fen AS refund_fen,
                       r.refund_no AS refund_request_no, r.status AS refund_status,
                       r.processing_state, r.attempt_no
                FROM ticket_orders o
                LEFT JOIN mock_payments p ON p.order_id = o.id
                LEFT JOIN refund_transactions x ON x.order_id = o.id
                LEFT JOIN refund_requests r ON r.order_id = o.id
                WHERE o.order_no = :no
                """).param("no", orderNo)
                .query((rs, index) -> new OrderRow(rs.getString("order_no"), rs.getString("status"),
                        rs.getLong("total_price_fen"), rs.getObject("created_at_utc", LocalDateTime.class),
                        rs.getObject("pay_deadline_at_utc", LocalDateTime.class),
                        rs.getObject("closed_at_utc", LocalDateTime.class), rs.getString("close_reason"),
                        rs.getObject("refunded_at_utc", LocalDateTime.class), rs.getString("payment_no"),
                        rs.getObject("payment_fen", Long.class), rs.getObject("paid_at_utc", LocalDateTime.class),
                        rs.getString("refund_txn_no"), rs.getObject("refund_fen", Long.class),
                        rs.getString("refund_request_no"), rs.getString("refund_status"),
                        rs.getString("processing_state"), rs.getObject("attempt_no", Integer.class)))
                .single();
    }

    private List<String> ticketStatuses(String orderNo) {
        return jdbc.sql("""
                SELECT t.status FROM electronic_tickets t JOIN ticket_orders o ON o.id = t.order_id
                WHERE o.order_no = :no ORDER BY t.ordinal
                """).param("no", orderNo).query(String.class).list();
    }

    private List<String> ticketsOf(String orderNo) {
        return jdbc.sql("""
                SELECT t.ticket_code FROM electronic_tickets t JOIN ticket_orders o ON o.id = t.order_id
                WHERE o.order_no = :no ORDER BY t.ordinal
                """).param("no", orderNo).query(String.class).list();
    }

    private String ticketStatusOf(String orderNo, String ticketCode) {
        return jdbc.sql("""
                SELECT t.status FROM electronic_tickets t JOIN ticket_orders o ON o.id = t.order_id
                WHERE o.order_no = :no AND t.ticket_code = :code
                """).param("no", orderNo).param("code", ticketCode).query(String.class).single();
    }

    private String orderStatus(String orderNo) {
        return jdbc.sql("SELECT status FROM ticket_orders WHERE order_no = :no")
                .param("no", orderNo).query(String.class).single();
    }

    private int count(String sql, String paramName, Object value) {
        return jdbc.sql(sql).param(paramName, value).query(Integer.class).single();
    }

    private int quotaEventCount() {
        return count("SELECT COUNT(*) FROM session_quota_events WHERE session_id = :sid", "sid", sessionId);
    }

    private int paymentCount() {
        return jdbc.sql("""
                SELECT COUNT(*) FROM mock_payments p JOIN ticket_orders o ON o.id = p.order_id
                WHERE o.session_id = :sid
                """).param("sid", sessionId).query(Integer.class).single();
    }

    private int redemptionCount() {
        return jdbc.sql("""
                SELECT COUNT(*) FROM ticket_redemptions r
                JOIN electronic_tickets t ON t.id = r.ticket_id
                JOIN ticket_orders o ON o.id = t.order_id
                WHERE o.session_id = :sid
                """).param("sid", sessionId).query(Integer.class).single();
    }

    private int closedEventCount(String orderNo) {
        return count("""
                SELECT COUNT(*) FROM session_quota_events e JOIN ticket_orders o ON o.id = e.order_id
                WHERE o.order_no = :no AND e.event_kind = 'ORDER_CLOSED'
                """, "no", orderNo);
    }

    private long idOfSession() {
        return jdbc.sql("SELECT id FROM visit_sessions WHERE code = :code")
                .param("code", SESSION).query(Long.class).single();
    }

    private long adminId() {
        return jdbc.sql("SELECT id FROM accounts WHERE username = :name")
                .param("name", ADMIN_USERNAME).query(Long.class).single();
    }

    // ---------- 指纹：九张表的行数与状态串 ----------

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
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(body)));
    }

    private Call report(String token, String mode, String date, String attraction, String session) throws Exception {
        return call(get(API + "/admin/reports").header("Authorization", token).param("mode", mode)
                .param("date", date).param("attractionCode", attraction).param("sessionCode", session));
    }

    private void assertReportMetrics(Call response, Object... fieldsAndValues) {
        for (int i = 0; i < fieldsAndValues.length; i += 2) {
            String field = (String) fieldsAndValues[i];
            assertThat(response.body().path("summary").path(field).asInt())
                    .as("报表 %s %s %s", response.body().path("mode"), response.body().path("date"), field)
                    .isEqualTo((int) fieldsAndValues[i + 1]);
        }
    }

    private Call adjust(String admin, int capacity, String requestId) throws Exception {
        return postJson("/admin/sessions/" + SESSION + "/quota-adjustments", admin, body(
                "requestId", requestId, "newCapacity", capacity, "reason", "M3.1 跨日验收调额"));
    }

    private Call createTicketType(String admin, String code, String name, int priceFen, String requestId)
            throws Exception {
        return postJson("/admin/sessions/" + SESSION + "/ticket-types", admin, body(
                "requestId", requestId, "code", code, "name", name, "unitPriceFen", priceFen,
                "refundRule", REFUND_RULE));
    }

    private Call refundPolicy(String admin, String code, String requestId) throws Exception {
        return call(put(API + "/admin/sessions/" + SESSION + "/ticket-types/" + code + "/refund-policy")
                .header("Authorization", admin).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(body("requestId", requestId, "code", "FULL_REFUND_BEFORE_START"))));
    }

    private Call createOrder(String token, String requestId, String type, int quantity, int expectedStatus)
            throws Exception {
        return postJson("/orders", token, body(
                "requestId", requestId, "sessionCode", SESSION, "ticketTypeCode", type, "quantity", quantity));
    }

    private Call pay(String token, String orderNo, String requestId, long amountFen, int expectedStatus)
            throws Exception {
        return postJson("/orders/" + orderNo + "/mock-payment", token, body(
                "requestId", requestId, "amountFen", amountFen));
    }

    private Call confirm(String token, String ticketCode, String requestId) throws Exception {
        return postJson("/checker/redemptions/confirm", token, body(
                "ticketCode", ticketCode, "requestId", requestId));
    }

    private String orderNo(Call call) {
        return call.body().path("orderNo").asText();
    }

    private List<String> ticketCodes(JsonNode issuance) {
        List<String> codes = new ArrayList<>();
        issuance.path("tickets").forEach(ticket -> codes.add(ticket.path("ticketCode").asText()));
        return codes;
    }

    private void assertCall(Call call, int status, String code) {
        assertThat(call.status()).as("HTTP 状态，响应体 " + call.body()).isEqualTo(status);
        if (code != null) {
            assertThat(call.body().path("code").asText()).as("错误码，响应体 " + call.body()).isEqualTo(code);
        }
    }

    private void registerTourist(String username) throws Exception {
        Call registered = call(post(API + "/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(body("username", username, "password", TOURIST_PASSWORD))));
        assertThat(registered.status()).as("注册 " + username + "，响应体 " + registered.body()).isEqualTo(201);
    }

    private String login(String endpoint, String username, String password) throws Exception {
        MvcResult result = mvc.perform(post(API + endpoint).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(body("username", username, "password", password))))
                .andReturn();
        JsonNode body = json.readTree(result.getResponse().getContentAsByteArray());
        assertThat(result.getResponse().getStatus()).as("登录 " + username + "，响应体 " + body).isEqualTo(200);
        return "Bearer " + body.path("token").asText();
    }

    private void assertBalance(int capacity, int available, int reserved, int sold, String label) {
        Balance balance = jdbc.sql("""
                SELECT capacity, available_count, reserved_count, sold_count FROM visit_sessions WHERE id = :id
                """).param("id", sessionId)
                .query((rs, index) -> new Balance(rs.getInt("capacity"), rs.getInt("available_count"),
                        rs.getInt("reserved_count"), rs.getInt("sold_count")))
                .single();
        assertThat(new int[]{balance.capacity(), balance.available(), balance.reserved(), balance.sold()})
                .as(label + " 票额（上限/可用/预留/已售）").containsExactly(capacity, available, reserved, sold);
        assertThat(balance.capacity()).as(label + " 四额恒等 capacity=available+reserved+sold")
                .isEqualTo(balance.available() + balance.reserved() + balance.sold());
        assertThat(balance.available()).isGreaterThanOrEqualTo(0);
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

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static LocalDateTime beijing(Instant instant) {
        return LocalDateTime.ofInstant(instant, BEIJING);
    }

    private static Map<String, Object> body(Object... pairs) {
        Map<String, Object> body = new LinkedHashMap<>();
        for (int index = 0; index < pairs.length; index += 2) {
            body.put((String) pairs[index], pairs[index + 1]);
        }
        return body;
    }

    // ---------- 记录 ----------

    private record Balance(int capacity, int available, int reserved, int sold) { }

    private record QuotaEvent(String kind, int capacity, int available, int reserved, int sold,
                              String orderNo, String actorRef, String reason, LocalDateTime occurredAt) { }

    private record OrderRow(String orderNo, String status, long totalPriceFen, LocalDateTime createdAt,
                            LocalDateTime payDeadlineAt, LocalDateTime closedAt, String closeReason,
                            LocalDateTime refundedAt, String paymentNo, Long paymentFen, LocalDateTime paidAt,
                            String refundTxnNo, Long refundFen, String refundRequestNo, String refundRequestStatus,
                            String refundProcessingState, Integer refundAttemptNo) { }

    private record TransitionRow(long orderId, String orderNo, int seqNo, String kind, String fromStatus,
                                 String toStatus, LocalDateTime occurredAt, String actorRef, String requestId,
                                 String sourceRef) { }

    private record TxnSummary(long paidFen, long refundFen, int orders, int payments, int issued,
                              int refundTickets, int redemptions) { }

    private record PlaySummary(long paidFen, long refundFen, int issued, int voided, int redemptions,
                               int expiredUnused, int capacity, int available, int reserved, int sold) { }

    private record AsOfSummary(int capacity, int available, int reserved, int sold, int orderCount,
                               String orderStatuses, int issued, int voided, int redeemed,
                               int expiredUnused) { }
}
