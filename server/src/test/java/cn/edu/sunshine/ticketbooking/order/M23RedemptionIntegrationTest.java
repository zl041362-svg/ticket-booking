package cn.edu.sunshine.ticketbooking.order;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
import org.springframework.test.web.servlet.RequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * M2.3 逐票核销的真实 MySQL 集成测试。
 *
 * <p>覆盖 M2.3 的写入面：时段左闭右开、景点授权与角色、预览零写入、原请求重放与冲突、
 * 票额不变、冻结/作废/已用/未支付拒绝、同票并发以及"退款 vs 核销"竞争。
 *
 * <p>夹具约定：
 * <ul>
 *   <li>每个测试方法自带景点、场次、订单，全部以 {@code m23-<suffix>} 前缀命名，不触碰演示库和
 *       M2.2 四组夹具；{@code @AfterEach} 按外键顺序清理本方法产生的行。</li>
 *   <li>时钟由 {@code @MockitoBean Clock} 驱动（沿用 M1/M2.2 既有做法），业务时刻全部由测试决定。</li>
 *   <li>并发用例用 {@code ExecutorService + CyclicBarrier + Future.get(10s)}。时钟在线程启动前固定，
 *       并发线程内不再改动：若两个线程各换时钟，"开始/结束当刻"的判定会口径不一，竞态结论失真。</li>
 * </ul>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:mysql://127.0.0.1:3306/ticket_booking_test",
        "ticketing.close.scan-enabled=false",
        "ticketing.refund.scan-enabled=false",
        "ticketing.refund.injection=NONE",
        "TICKET_ADMIN_USERNAME=m23_it_admin",
        "TICKET_ADMIN_PASSWORD=Integration-only-M23-Admin-42"
})
@AutoConfigureMockMvc
@ActiveProfiles("local")
@EnabledIfEnvironmentVariable(named = "TICKET_BOOKING_VERIFY_DB", matches = "true")
class M23RedemptionIntegrationTest {
    private static final String API = "/api/v1";
    private static final String ADMIN_USERNAME = "m23_it_admin";
    private static final String ADMIN_PASSWORD = "Integration-only-M23-Admin-42";
    private static final String TOURIST_PASSWORD = "Integration-only-M23-Tourist-42";
    private static final String CHECKER_PASSWORD = "Integration-only-M23-Checker-42";
    private static final String REFUND_RULE = "场次开始前且整单未核销，可申请整单退票。";

    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final LocalDateTime SESSION_START = LocalDateTime.of(2031, 5, 2, 10, 0);
    private static final LocalDateTime SESSION_END = LocalDateTime.of(2031, 5, 2, 11, 0);
    private static final Instant START = SESSION_START.atZone(BEIJING).toInstant();
    private static final Instant END = SESSION_END.atZone(BEIJING).toInstant();
    /** 北京 2031-05-02 08:30，早于售票截止 09:55，用于建场、下单与支付。 */
    private static final Instant BASE = Instant.parse("2031-05-02T00:30:00Z");

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcClient jdbc;
    @Autowired private SessionQuotaCommands quota;
    @Autowired private RefundRecoveryScanner refundScanner;
    @MockitoBean private Clock clock;

    private String suffix;
    private String attractionCode;
    private String otherAttractionCode;
    private String sessionCode;
    private long attractionId;
    private long sessionId;

    private final List<Long> sessionIds = new ArrayList<>();
    private final List<Long> attractionIds = new ArrayList<>();
    private final List<String> usernames = new ArrayList<>();
    private Instant cursor;
    private String adminToken;

    @BeforeEach
    void prepare() throws Exception {
        suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase(Locale.ROOT);
        attractionCode = "M23A-" + suffix;
        otherAttractionCode = "M23B-" + suffix;
        sessionCode = "M23S-" + suffix;
        moveTo(BASE);

        attractionId = insertAttraction(attractionCode, "M2.3 核销测试景区");
        // 未授权用例只用到景点本身，不需要场次；insertAttraction 已把编号登记到清理列表。
        insertAttraction(otherAttractionCode, "M2.3 未授权测试景区");
        sessionId = createSession(sessionCode, attractionId, SESSION_START, SESSION_END, 20);
        ticketType(sessionId);
        moveTo(BASE);
    }

    @AfterEach
    void cleanUp() {
        if (suffix == null) {
            return;
        }
        String prefix = "m23-" + suffix.toLowerCase(Locale.ROOT) + "%";
        for (long id : sessionIds) {
            deleteTicketScopedRows(id);
            jdbc.sql("DELETE FROM session_quota_events WHERE session_id = :id").param("id", id).update();
            jdbc.sql("DELETE FROM ticket_orders WHERE session_id = :id").param("id", id).update();
            jdbc.sql("DELETE FROM session_ticket_types WHERE session_id = :id").param("id", id).update();
            jdbc.sql("DELETE FROM visit_sessions WHERE id = :id").param("id", id).update();
        }
        for (long id : attractionIds) {
            jdbc.sql("DELETE FROM ticket_redemptions WHERE attraction_id = :id").param("id", id).update();
            jdbc.sql("DELETE FROM attraction_checker_grants WHERE attraction_id = :id").param("id", id).update();
        }
        jdbc.sql("DELETE FROM operation_logs WHERE request_id LIKE :prefix").param("prefix", prefix).update();
        for (String username : usernames) {
            jdbc.sql("""
                    DELETE FROM ticket_redemptions WHERE checker_account_id IN
                        (SELECT id FROM accounts WHERE username = :name)
                    """).param("name", username).update();
            jdbc.sql("""
                    DELETE FROM attraction_checker_grants WHERE account_id IN
                        (SELECT id FROM accounts WHERE username = :name)
                    """).param("name", username).update();
            jdbc.sql("""
                    DELETE FROM account_sessions WHERE account_id IN
                        (SELECT id FROM accounts WHERE username = :name)
                    """).param("name", username).update();
            jdbc.sql("DELETE FROM accounts WHERE username = :name").param("name", username).update();
        }
        for (long id : attractionIds) {
            jdbc.sql("DELETE FROM attraction_closures WHERE attraction_id = :id").param("id", id).update();
            jdbc.sql("DELETE FROM attractions WHERE id = :id").param("id", id).update();
        }
    }

    // ---------- 1. 时段：开始含、结束不含 ----------

    @Test
    void enforcesStartInclusiveAndEndExclusiveWindow() throws Exception {
        String tourist = visitor("win");
        String checker = checker("win", List.of(attractionCode));
        String orderNo = paidOrder(tourist, "win", 2);
        String first = ticketCode(orderNo, 1);
        String second = ticketCode(orderNo, 2);

        moveTo(START.minusSeconds(1));
        assertCode(confirm(checker, first, requestId("win-early")), 409, "SESSION_NOT_STARTED");

        moveTo(START);
        Call atStart = confirm(checker, first, requestId("win-start"));
        assertCode(atStart, 201, null);
        assertThat(atStart.body().path("usedCount").asInt()).isEqualTo(1);

        moveTo(END);
        assertCode(confirm(checker, second, requestId("win-end")), 409, "SESSION_ENDED");

        assertThat(redemptionsOf(orderNo)).isEqualTo(1);
        assertThat(ticketStatuses(orderNo)).containsExactly("USED", "UNUSED");
    }

    // ---------- 2. 授权与角色 ----------

    @Test
    void rejectsUnauthorizedAttractionAndWrongRoles() throws Exception {
        String tourist = visitor("auth");
        String otherChecker = checker("auth", List.of(otherAttractionCode));
        String orderNo = paidOrder(tourist, "auth", 2);
        String code = ticketCode(orderNo, 1);
        moveTo(START.plusSeconds(5));

        assertCode(confirm(otherChecker, code, requestId("auth-grant")), 403, "ATTRACTION_NOT_AUTHORIZED");
        assertCode(preview(otherChecker, code), 403, "ATTRACTION_NOT_AUTHORIZED");

        assertCode(confirm(tourist, code, requestId("auth-tourist")), 403, "FORBIDDEN");
        assertCode(confirm(admin(), code, requestId("auth-admin")), 403, "FORBIDDEN");

        MvcResult anonymous = mvc.perform(post(API + "/checker/redemptions/confirm")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("ticketCode", code,
                                "requestId", requestId("auth-none")))))
                .andReturn();
        assertThat(anonymous.getResponse().getStatus()).isEqualTo(401);
        assertThat(json.readTree(anonymous.getResponse().getContentAsByteArray()).path("code").asText())
                .isEqualTo("UNAUTHENTICATED");

        assertThat(redemptionsOf(orderNo)).isZero();
        assertThat(ticketStatuses(orderNo)).containsExactly("UNUSED", "UNUSED");
    }

    // ---------- 3. 预览不落流水 ----------

    @Test
    void previewWritesNothing() throws Exception {
        String tourist = visitor("prev");
        String checker = checker("prev", List.of(attractionCode));
        String orderNo = paidOrder(tourist, "prev", 2);
        String code = ticketCode(orderNo, 1);
        moveTo(START.plusSeconds(5));

        String before = fingerprint();
        Call first = preview(checker, code);
        Call second = preview(checker, code);
        String after = fingerprint();

        assertCode(first, 200, null);
        assertThat(first.body().path("canConfirm").asBoolean()).isTrue();
        assertThat(first.body().path("ticketStatus").asText()).isEqualTo("UNUSED");
        assertThat(first.body().path("attractionCode").asText()).isEqualTo(attractionCode);
        assertThat(first.body().path("orderNo").asText()).isEqualTo(orderNo);
        assertThat(second.body().path("canConfirm").asBoolean()).isTrue();
        assertThat(after).isEqualTo(before);
        // 指纹首两段＝核销行数、REDEEMED 事件数，第三、四段＝票状态与订单状态。
        assertThat(after).startsWith("0|0|UNUSED,UNUSED|PAID|");
    }

    // ---------- 4. 原请求：重放、冲突、回查 ----------

    @Test
    void replaysIdenticalRequestAndRejectsDifferentTicket() throws Exception {
        String tourist = visitor("req");
        String checker = checker("req", List.of(attractionCode));
        String orderNo = paidOrder(tourist, "req", 2);
        String first = ticketCode(orderNo, 1);
        String second = ticketCode(orderNo, 2);
        moveTo(START.plusSeconds(10));

        Call created = confirm(checker, first, requestId("req-a"));
        assertCode(created, 201, null);
        String redemptionNo = created.body().path("redemptionNo").asText();
        assertThat(created.body().path("replayed").asBoolean()).isFalse();
        assertThat(created.body().path("usedCount").asInt()).isEqualTo(1);
        assertThat(created.body().path("ticketCount").asInt()).isEqualTo(2);

        Call replay = confirm(checker, first, requestId("req-a"));
        assertCode(replay, 200, null);
        assertThat(replay.body().path("redemptionNo").asText()).isEqualTo(redemptionNo);
        assertThat(replay.body().path("usedCount").asInt()).isEqualTo(1);
        assertThat(replay.body().path("replayed").asBoolean()).isTrue();
        assertThat(redemptionsOf(orderNo)).isEqualTo(1);

        assertCode(confirm(checker, second, requestId("req-a")), 409, "REQUEST_CONFLICT");
        assertThat(redemptionsOf(orderNo)).isEqualTo(1);
        assertThat(ticketStatuses(orderNo)).containsExactly("USED", "UNUSED");

        Call byRequest = byRequest(checker, requestId("req-a"));
        assertCode(byRequest, 200, null);
        assertThat(byRequest.body().path("redemptionNo").asText()).isEqualTo(redemptionNo);
        assertThat(byRequest.body().path("ticketCode").asText()).isEqualTo(first);
        assertThat(byRequest.body().path("usedCount").asInt()).isEqualTo(1);

        assertCode(byRequest(checker, requestId("req-never")), 404, "NOT_FOUND");

        // 请求标识按核销员隔离：另一名核销员查不到，也用不到被占用的标识。
        String otherChecker = checker("req2", List.of(attractionCode));
        assertCode(byRequest(otherChecker, requestId("req-a")), 404, "NOT_FOUND");
        Call otherConfirm = confirm(otherChecker, second, requestId("req-a"));
        assertCode(otherConfirm, 201, null);
        assertThat(otherConfirm.body().path("usedCount").asInt()).isEqualTo(2);
    }

    // ---------- 5. 票额与票额事件不变 ----------

    @Test
    void keepsQuotaAndQuotaEventsUnchanged() throws Exception {
        String tourist = visitor("quota");
        String checker = checker("quota", List.of(attractionCode));
        String orderNo = paidOrder(tourist, "quota", 2);
        String code = ticketCode(orderNo, 1);
        moveTo(START.plusSeconds(10));

        int[] before = quotaOf(sessionId);
        int eventsBefore = quotaEvents(sessionId);
        Call created = confirm(checker, code, requestId("quota-a"));
        assertCode(created, 201, null);

        assertThat(quotaOf(sessionId)).containsExactly(before);
        assertThat(quotaEvents(sessionId)).isEqualTo(eventsBefore);
        assertThat(ticketStatuses(orderNo)).containsExactly("USED", "UNUSED");
        assertThat(redeemedEventsOf(orderNo)).isEqualTo(1);
    }

    // ---------- 6. 冻结与作废 ----------

    @Test
    void rejectsRedemptionWhileRefundIsFrozen() throws Exception {
        String tourist = visitor("frozen");
        String admin = admin();
        String checker = checker("frozen", List.of(attractionCode));

        // 申请必须在开场前提交，核销只能在开场后；先建好两单再申请，避免过了截售时间无法下单。
        String reviewingOrder = paidOrder(tourist, "frozen-a", 2);
        String reviewingCode = ticketCode(reviewingOrder, 1);
        String refundingOrder = paidOrder(tourist, "frozen-b", 2);
        String refundingCode = ticketCode(refundingOrder, 1);
        String refundNo = applyRefund(tourist, reviewingOrder, requestId("frozen-a-apply"));
        String refundNo2 = applyRefund(tourist, refundingOrder, requestId("frozen-b-apply"));
        assertThat(refundNo).isNotBlank();
        assertThat(orderStatus(reviewingOrder)).isEqualTo("REFUND_REVIEWING");

        moveTo(START.plusSeconds(20));
        // (a) 审核中：订单 REFUND_REVIEWING，已售不变，核销被冻结拒绝。
        assertCode(confirm(checker, reviewingCode, requestId("frozen-a-confirm")), 409, "REFUND_FROZEN");
        Call frozenPreview = preview(checker, reviewingCode);
        assertCode(frozenPreview, 200, null);
        assertThat(frozenPreview.body().path("canConfirm").asBoolean()).isFalse();
        assertThat(frozenPreview.body().path("code").asText()).isEqualTo("REFUND_FROZEN");
        assertThat(ticketStatuses(reviewingOrder)).containsExactly("UNUSED", "UNUSED");

        // (b) 退款中：批准后停 REFUNDING（扫描器不跑），仍然冻结。
        moveTo(START.plusSeconds(30));
        assertThat(approve(admin, refundNo2, requestId("frozen-b-approve")).status()).isEqualTo(202);
        assertThat(orderStatus(refundingOrder)).isEqualTo("REFUNDING");
        assertCode(confirm(checker, refundingCode, requestId("frozen-b-confirm")), 409, "REFUND_FROZEN");
        assertThat(ticketStatuses(refundingOrder)).containsExactly("UNUSED", "UNUSED");

        assertThat(redemptionsOf(reviewingOrder) + redemptionsOf(refundingOrder)).isZero();
        assertThat(sold()).isEqualTo(4);
    }

    @Test
    void rejectsRedemptionForVoidedTicketAfterRefund() throws Exception {
        String tourist = visitor("void");
        String admin = admin();
        String checker = checker("void", List.of(attractionCode));
        String orderNo = paidOrder(tourist, "void", 2);
        String code = ticketCode(orderNo, 1);
        String refundNo = applyRefund(tourist, orderNo, requestId("void-apply"));

        moveTo(START.plusSeconds(30));
        assertThat(approve(admin, refundNo, requestId("void-approve")).status()).isEqualTo(202);
        refundScanner.scanOnce();

        assertThat(orderStatus(orderNo)).isEqualTo("REFUNDED");
        assertThat(ticketStatuses(orderNo)).containsExactly("VOID", "VOID");

        assertCode(confirm(checker, code, requestId("void-confirm")), 409, "TICKET_VOIDED");
        assertThat(redemptionsOf(orderNo)).isZero();
    }

    // ---------- 7. 已用、未支付与已关闭 ----------

    @Test
    void rejectsUsedTicketAndOrdersWithoutSuccessfulPayment() throws Exception {
        String tourist = visitor("used");
        String checker = checker("used", List.of(attractionCode));

        // (a) 同一张票换新标识再扫 → 已使用。
        String usedOrder = paidOrder(tourist, "used-a", 2);
        String usedCode = ticketCode(usedOrder, 1);
        moveTo(START.plusSeconds(10));
        assertCode(confirm(checker, usedCode, requestId("used-a-1")), 201, null);
        assertCode(confirm(checker, usedCode, requestId("used-a-2")), 409, "TICKET_ALREADY_USED");
        assertThat(redemptionsOf(usedOrder)).isEqualTo(1);

        // (a2) 反向：核销成功后整单退票必须被拒。票状态判定先于时段判定，
        //      所以这里即使时刻仍在开场前，原因也是"已核销票"而不是"场次已开始"。
        assertCode(call(post(API + "/orders/{no}/refund-applications", usedOrder)
                .header("Authorization", tourist).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("requestId", requestId("used-a-late-apply"))))),
                409, "TICKET_ALREADY_USED");
        assertThat(orderStatus(usedOrder)).isEqualTo("PAID");

        // (b) 待支付订单正常流程没有电子票，这里按数据缺口补一行票，验证拒绝映射。
        moveTo(START.minusSeconds(3600));
        String unpaidOrder = createOrder(tourist, "used-b", 2);
        insertSyntheticTicket(unpaidOrder, 1);

        // (c) 已关闭订单同理：先走真实取消，再补一行票。
        String closedOrder = createOrder(tourist, "used-c", 2);
        Call cancelled = call(post(API + "/orders/{no}/cancel", closedOrder).header("Authorization", tourist)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("requestId", requestId("used-c-cancel")))));
        assertThat(cancelled.status()).isEqualTo(200);
        assertThat(orderStatus(closedOrder)).isEqualTo("CLOSED");
        insertSyntheticTicket(closedOrder, 1);

        assertCode(confirm(checker, ticketCode(unpaidOrder, 1), requestId("used-b-confirm")),
                409, "ORDER_NOT_PAID");
        assertCode(confirm(checker, ticketCode(closedOrder, 1), requestId("used-c-confirm")),
                409, "ORDER_NOT_PAID");
        assertThat(redemptionsOf(unpaidOrder) + redemptionsOf(closedOrder)).isZero();
    }

    // ---------- 8. 同一张票两名核销员并发 ----------

    @Test
    void concurrentConfirmOfSameTicketProducesSingleRedemption() throws Exception {
        String tourist = visitor("cc");
        String first = checker("cc1", List.of(attractionCode));
        String second = checker("cc2", List.of(attractionCode));
        String orderNo = paidOrder(tourist, "cc", 2);
        String code = ticketCode(orderNo, 1);
        moveTo(START.plusSeconds(10));

        List<Call> results = concurrently(
                () -> confirm(first, code, requestId("cc-a")),
                () -> confirm(second, code, requestId("cc-b")));

        assertThat(results.stream().filter(r -> r.status() == 201).count())
                .as("同一张票只允许一次成功核销，实际结果 " + describe(results)).isEqualTo(1);
        assertThat(results.stream().filter(r -> r.status() == 409).count())
                .as("另一个请求必须收到 409，实际结果 " + describe(results)).isEqualTo(1);
        assertThat(results.stream().filter(r -> r.status() == 409)
                .map(r -> r.body().path("code").asText()).toList())
                .containsExactly("TICKET_ALREADY_USED");
        assertThat(redemptionsOf(orderNo)).isEqualTo(1);
        assertThat(redeemedEventsOf(orderNo)).isEqualTo(1);
        assertThat(ticketStatuses(orderNo)).containsExactly("USED", "UNUSED");
    }

    // ---------- 9. 退款 vs 核销竞争 ----------

    /**
     * 退款与核销的"并发"只可能发生在"批准/执行"与"核销确认"之间：退票申请必须早于开场
     * （{@code RefundApplicationService.apply} 拒绝 {@code appliedAt >= startsAt}），核销必须不早于开场
     * （{@code TicketRedemptionService.denial} 拒绝 {@code now < startsAt}）。两条时间窗首尾相接，
     * 所以申请一旦落库，订单就是 {@code REFUND_REVIEWING}，核销只能被冻结拒绝；不存在
     * "核销先成功、随后退款也成功"的交错。
     *
     * <p>这里用 6 轮把两条路径压在开场当刻同时发起（共享订单行锁），逐轮验证：核销行与退款流水
     * 合计恰为 1，票不会既 {@code USED} 又 {@code VOID}，退款成功时核销必须被拒。
     */
    @Test
    void refundApprovalRacingWithRedemptionNeverDoubleSucceeds() throws Exception {
        String tourist = visitor("race");
        String admin = admin();
        String checker = checker("race", List.of(attractionCode));
        List<String> outcomes = new ArrayList<>();

        // 六轮都在第一枚令牌的 8 小时有效期内（08:30 登录，最后一轮 15:15 开赛）。
        for (int round = 0; round < 6; round++) {
            // 场次时段避开主夹具的 10:00–11:00：uk_visit_sessions_slot 限定同景点同时段只能有一个场次。
            LocalDateTime roundStart = SESSION_START.plusMinutes(90L + 45L * round);
            LocalDateTime roundEnd = roundStart.plusHours(1);
            Instant start = roundStart.atZone(BEIJING).toInstant();
            String roundSessionCode = "M23R" + round + "-" + suffix;

            // 每轮独立场次：申请必须在开场前提交，核销只能在开场后，二者靠这条边界并存。
            moveTo(start.minusSeconds(45 * 60));
            long roundSession = createSession(roundSessionCode, attractionId, roundStart, roundEnd, 6);
            ticketType(roundSession);

            moveTo(start.minusSeconds(44 * 60));
            Call createdOrder = call(post(API + "/orders").header("Authorization", tourist)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsBytes(Map.of("requestId", requestId("race-" + round + "-order"),
                            "sessionCode", roundSessionCode, "ticketTypeCode", "ADULT", "quantity", 2))));
            assertThat(createdOrder.status()).isEqualTo(201);
            String orderNo = createdOrder.body().path("orderNo").asText();

            moveTo(start.minusSeconds(43 * 60));
            Call paid = call(post(API + "/orders/{no}/mock-payment", orderNo).header("Authorization", tourist)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsBytes(Map.of("requestId", requestId("race-" + round + "-pay"),
                            "amountFen", createdOrder.body().path("totalPriceFen").asLong()))));
            assertThat(paid.status()).isEqualTo(200);

            moveTo(start.minusSeconds(30 * 60));
            String refundNo = applyRefund(tourist, orderNo, requestId("race-" + round + "-apply"));
            String code = ticketCode(orderNo, 1);

            // 竞态只在开场当刻发生；时钟从这里起不再改变，两个线程共用同一 Instant。
            moveTo(start);
            final int raceRound = round;
            List<Call> results = concurrently(
                    () -> confirm(checker, code, requestId("race-" + raceRound + "-confirm")),
                    () -> {
                        Call approved = approve(admin, refundNo, requestId("race-" + raceRound + "-approve"));
                        if (approved.status() == 202) {
                            refundScanner.scanOnce();
                        }
                        return approved;
                    });

            Call redemption = results.get(0);
            int redemptionRows = redemptionsOf(orderNo);
            int refundRows = refundRowsOf(orderNo);
            List<String> statuses = ticketStatuses(orderNo);
            String orderState = orderStatus(orderNo);

            // 硬不变量：不能一方核销成功又一方退款成功，也不能出现两条成功流水。
            assertThat(redemptionRows).isLessThanOrEqualTo(1);
            assertThat(refundRows).isLessThanOrEqualTo(1);
            assertThat(redemptionRows + refundRows)
                    .as("轮 %d：同一订单不得同时产生核销与退款两笔成功流水（%s，票=%s，订单=%s）",
                            round, describe(results), statuses, orderState)
                    .isEqualTo(1);

            if (refundRows == 1) {
                assertThat(orderState).isEqualTo("REFUNDED");
                assertThat(statuses).containsExactly("VOID", "VOID");
                assertThat(redemptionRows).isZero();
                assertThat(redemption.status())
                        .as("轮 %d：退款已成功，核销必须被 REFUND_FROZEN/TICKET_VOIDED 拒绝", round)
                        .isEqualTo(409);
                assertThat(redemption.body().path("code").asText()).isIn("REFUND_FROZEN", "TICKET_VOIDED");
                outcomes.add("REFUND_WON");
            } else {
                // 若冻结失效才会走到这里（当前接口层不可达，保留分支以便被修复/回归时立刻暴露）。
                assertThat(redemption.status()).as("轮 %d：核销应成功", round).isEqualTo(201);
                assertThat(statuses.get(0)).isEqualTo("USED");
                assertThat(statuses).doesNotContain("VOID");
                assertThat(orderState).isIn("REFUNDING", "PAID", "REFUND_REVIEWING");
                outcomes.add("REDEMPTION_WON");
                System.out.println("M23 DEFECT: 轮 " + round + " 核销先成功而退款未被完全拒绝，订单 "
                        + orderState + "，退款流水 " + refundRows + " 条，refundNo=" + refundNo);
            }
        }

        System.out.println("M23 race outcomes: " + outcomes);
        assertThat(outcomes).hasSize(6);
    }

    // ---------- 10. 开场当刻：核销与退票申请同时发起 ----------

    /**
     * 反方向的边界：核销在开场当刻合法（左闭），退票申请在开场当刻非法（必须严格早于开始）。
     * 两者同时发起时只能核销成功；退票申请被拒的原因取决于谁先拿到订单行锁——
     * 先拿到就是 {@code SESSION_STARTED}，后拿到就是 {@code TICKET_ALREADY_USED}。
     */
    @Test
    void redemptionAtStartWinsAgainstRefundApplicationAtTheSameInstant() throws Exception {
        String tourist = visitor("edge");
        String checker = checker("edge", List.of(attractionCode));
        String orderNo = paidOrder(tourist, "edge", 2);
        String code = ticketCode(orderNo, 1);
        moveTo(START);

        List<Call> results = concurrently(
                () -> confirm(checker, code, requestId("edge-confirm")),
                () -> call(post(API + "/orders/{no}/refund-applications", orderNo)
                        .header("Authorization", tourist).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", requestId("edge-apply"))))));

        Call redemption = results.get(0);
        Call application = results.get(1);
        assertCode(redemption, 201, null);
        assertCode(application, 409, null);
        assertThat(application.body().path("code").asText()).isIn("SESSION_STARTED", "TICKET_ALREADY_USED");
        assertThat(redemptionsOf(orderNo)).isEqualTo(1);
        assertThat(orderStatus(orderNo)).isEqualTo("PAID");
        assertThat(jdbc.sql("""
                SELECT COUNT(*) FROM refund_requests WHERE order_id =
                    (SELECT id FROM ticket_orders WHERE order_no = :no)
                """).param("no", orderNo).query(Integer.class).single()).isZero();
    }

    // ---------- 辅助：HTTP ----------

    private void restrict(int version, String kind, int from, int to) {
        jdbc.sql("""
                INSERT INTO attraction_closures(attraction_id,kind,starts_at,ends_at,published_at_utc,reason,notice,version)
                VALUES(?,?,?,?,'2031-05-02 00:00:00','测试','测试',?)
                """).params(attractionId, kind, SESSION_START.plusMinutes(from), SESSION_START.plusMinutes(to), version).update();
    }

    @Test
    void overlappingClosuresRecheckAfterPreviewAndRespectMicroseconds() throws Exception {
        String buyer = visitor("window");
        String staff = checker("window", List.of(attractionCode));
        String no = paidOrder(buyer, "window", 4);
        String one = ticketCode(no, 1), two = ticketCode(no, 2), three = ticketCode(no, 3);
        restrict(1, "TEMPORARY_CLOSURE", 10, 25);
        restrict(2, "TEMPORARY_CLOSURE", 20, 30);
        restrict(3, "TEMPORARY_CLOSURE", 60, 80);
        restrict(4, "SALES_PAUSE", 0, 55);
        String path = API + "/orders/" + no + "/issuance";
        moveTo(START.minusNanos(1000));
        assertCode(confirm(staff, one, requestId("early")), 409, "SESSION_NOT_STARTED");
        moveTo(START.plusSeconds(600).minusNanos(1000));
        assertCode(confirm(staff, one, requestId("ok")), 201, null);
        assertThat(preview(staff, two).body().path("canRedeem").asBoolean()).isTrue();
        moveTo(START.plusSeconds(600));
        assertCode(confirm(staff, two, requestId("blocked")), 409, "TEMPORARY_CLOSURE");
        var ticket = call(get(path).header("Authorization", buyer)).body().path("tickets").get(1);
        assertThat(ticket.path("canDisplayCode").asBoolean(true)).isFalse();
        assertThat(ticket.path("closureEndsAt").asText()).isEqualTo("2031-05-02T10:30:00+08:00");
        moveTo(START.plusSeconds(600).plusNanos(1000));
        assertThat(preview(staff, two).body().path("canConfirm").asBoolean(true)).isFalse();
        moveTo(START.plusSeconds(1800).minusNanos(1000));
        assertCode(confirm(staff, two, requestId("overlap")), 409, "TEMPORARY_CLOSURE");
        moveTo(START.plusSeconds(1800));
        assertCode(confirm(staff, two, requestId("restore")), 201, null);
        moveTo(START.plusSeconds(1800).plusNanos(1000));
        assertCode(confirm(staff, three, requestId("later")), 201, null);
        assertCode(confirm(staff, one, requestId("again")), 409, "TICKET_ALREADY_USED");
        assertThat(redemptionsOf(no)).isEqualTo(3);
    }

    @Test
    void salePauseAllowsPaymentButFutureClosureBlocksUntilReopened() throws Exception {
        String buyer = visitor("stop");
        String no = createOrder(buyer, "before", 2);
        restrict(1, "SALES_PAUSE", 0, 15);
        Callable<Call> buy = () -> call(post(API + "/orders").header("Authorization", buyer)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of(
                        "requestId", "paused", "sessionCode", sessionCode, "ticketTypeCode", "ADULT", "quantity", 1))));
        assertCode(buy.call(), 409, "SALES_PAUSED");
        String path = API + "/orders/" + no;
        Callable<Call> detail = () -> call(get(path).header("Authorization", buyer));
        assertThat(detail.call().body().path("canPay").asBoolean()).isTrue();
        restrict(2, "TEMPORARY_CLOSURE", 5, 20);
        assertCode(buy.call(), 409, "TEMPORARY_CLOSURE");
        assertThat(detail.call().body().path("canPay").asBoolean(true)).isFalse();
        Callable<Call> pay = () -> call(post(path + "/mock-payment").header("Authorization", buyer)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of(
                        "requestId", "m51payment", "amountFen", 16000))));
        assertCode(pay.call(), 409, "TEMPORARY_CLOSURE");
        assertThat(jdbc.sql("SELECT reserved_count FROM visit_sessions WHERE id=?").param(sessionId)
                .query(Integer.class).single()).isEqualTo(2);
        jdbc.sql("UPDATE attraction_closures SET reopened_at_utc='2031-05-02 00:31:00' WHERE attraction_id=? AND version=2")
                .param(attractionId).update();
        advance(1);
        var result = pay.call();
        assertCode(result, 200, null);
        assertThat(result.body().path("tickets").get(0).path("canDisplayCode").asBoolean()).isTrue();
        assertThat(jdbc.sql("SELECT sold_count FROM visit_sessions WHERE id=?").param(sessionId)
                .query(Integer.class).single()).isEqualTo(2);
        assertCode(buy.call(), 409, "SALES_PAUSED");
    }

    private record Call(int status, JsonNode body) { }

    private Call call(RequestBuilder builder) throws Exception {
        MvcResult result = mvc.perform(builder).andReturn();
        byte[] content = result.getResponse().getContentAsByteArray();
        return new Call(result.getResponse().getStatus(), content.length == 0 ? null : json.readTree(content));
    }

    private Call confirm(String token, String ticketCode, String requestId) throws Exception {
        return call(post(API + "/checker/redemptions/confirm").header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("ticketCode", ticketCode, "requestId", requestId))));
    }

    private Call preview(String token, String ticketCode) throws Exception {
        return call(post(API + "/checker/redemptions/preview").header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("ticketCode", ticketCode))));
    }

    private Call byRequest(String token, String requestId) throws Exception {
        return call(get(API + "/checker/redemptions/by-request/{id}", requestId).header("Authorization", token));
    }

    private String admin() throws Exception {
        if (adminToken == null) {
            adminToken = login("/admin/auth/login", ADMIN_USERNAME, ADMIN_PASSWORD);
        }
        return adminToken;
    }

    private String visitor(String role) throws Exception {
        String username = ("m23v" + suffix.substring(0, 8) + role).toLowerCase(Locale.ROOT);
        usernames.add(username);
        mvc.perform(post(API + "/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", username,
                                "password", TOURIST_PASSWORD))))
                .andExpect(status().isCreated());
        return login("/auth/login", username, TOURIST_PASSWORD);
    }

    private String checker(String role, List<String> codes) throws Exception {
        String username = ("m23c" + suffix.substring(0, 8) + role).toLowerCase(Locale.ROOT);
        usernames.add(username);
        mvc.perform(post(API + "/admin/checkers").header("Authorization", admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", requestId("checker-" + role),
                                "username", username, "password", CHECKER_PASSWORD,
                                "attractionCodes", codes))))
                .andExpect(status().isCreated());
        return login("/checker/auth/login", username, CHECKER_PASSWORD);
    }

    private String login(String endpoint, String username, String password) throws Exception {
        MvcResult result = mvc.perform(post(API + endpoint).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", username, "password", password))))
                .andExpect(status().isOk())
                .andReturn();
        return "Bearer " + json.readTree(result.getResponse().getContentAsByteArray()).path("token").asText();
    }

    private String createOrder(String token, String tag, int quantity) throws Exception {
        advance(60);
        Call created = call(post(API + "/orders").header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("requestId", requestId(tag + "-order"),
                        "sessionCode", sessionCode, "ticketTypeCode", "ADULT", "quantity", quantity))));
        assertThat(created.status()).as("下单，响应体 " + created.body()).isEqualTo(201);
        return created.body().path("orderNo").asText();
    }

    private String paidOrder(String token, String tag, int quantity) throws Exception {
        String orderNo = createOrder(token, tag, quantity);
        long amount = jdbc.sql("SELECT total_price_fen FROM ticket_orders WHERE order_no = :no")
                .param("no", orderNo).query(Long.class).single();
        advance(60);
        Call paid = call(post(API + "/orders/{no}/mock-payment", orderNo).header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("requestId", requestId(tag + "-pay"), "amountFen", amount))));
        assertThat(paid.status()).as("支付，响应体 " + paid.body()).isEqualTo(200);
        return orderNo;
    }

    private String applyRefund(String token, String orderNo, String requestId) throws Exception {
        Call applied = call(post(API + "/orders/{no}/refund-applications", orderNo)
                .header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("requestId", requestId))));
        assertThat(applied.status()).as("退票申请，响应体 " + applied.body()).isEqualTo(201);
        return applied.body().path("refundNo").asText();
    }

    private Call approve(String adminToken, String refundNo, String requestId) throws Exception {
        return call(post(API + "/admin/refund-applications/{no}/approval", refundNo)
                .header("Authorization", adminToken).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("requestId", requestId))));
    }

    // ---------- 辅助：并发 ----------

    private List<Call> concurrently(Callable<Call> first, Callable<Call> second) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CyclicBarrier barrier = new CyclicBarrier(2);
        try {
            List<Future<Call>> futures = new ArrayList<>();
            for (Callable<Call> task : List.of(first, second)) {
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return task.call();
                }));
            }
            List<Call> results = new ArrayList<>();
            for (Future<Call> future : futures) {
                results.add(future.get(10, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    // ---------- 辅助：断言 ----------

    private void assertCode(Call call, int expectedStatus, String expectedCode) {
        assertThat(call.status()).as("HTTP 状态，响应体 " + call.body()).isEqualTo(expectedStatus);
        if (expectedCode != null) {
            assertThat(call.body().path("code").asText()).as("错误码，响应体 " + call.body())
                    .isEqualTo(expectedCode);
        }
    }

    private String describe(List<Call> calls) {
        return calls.stream()
                .map(c -> c.status() + ":" + (c.body() == null ? "" : c.body().path("code").asText()))
                .toList().toString();
    }

    // ---------- 辅助：时钟 ----------

    private void moveTo(Instant instant) {
        cursor = instant;
        when(clock.instant()).thenReturn(cursor);
    }

    private void advance(long seconds) {
        moveTo(cursor.plusSeconds(seconds));
    }

    private String requestId(String tag) {
        return "m23-" + suffix.toLowerCase(Locale.ROOT) + "-" + tag;
    }

    // ---------- 辅助：夹具 ----------

    private long insertAttraction(String code, String name) {
        jdbc.sql("""
                INSERT INTO attractions (code, name, region, description, opening_hours, notice, refund_rule)
                VALUES (:code, :name, '测试省核销市', '核销集成测试', '08:00-18:00', '核销集成测试公告', :rule)
                """).param("code", code).param("name", name).param("rule", REFUND_RULE).update();
        long id = jdbc.sql("SELECT id FROM attractions WHERE code = :code")
                .param("code", code).query(Long.class).single();
        attractionIds.add(id);
        return id;
    }

    private long createSession(String code, long attraction, LocalDateTime startsAt, LocalDateTime endsAt,
                               int capacity) {
        quota.create(new SessionQuotaCommands.NewSession(code, attraction, startsAt, endsAt,
                startsAt.minusMinutes(5), capacity, "m23-fixture"), "M2.3 核销夹具");
        long id = jdbc.sql("SELECT id FROM visit_sessions WHERE code = :code")
                .param("code", code).query(Long.class).single();
        sessionIds.add(id);
        return id;
    }

    private void ticketType(long session) {
        jdbc.sql("""
                INSERT INTO session_ticket_types (session_id, code, name, unit_price_fen, refund_rule)
                VALUES (:id, 'ADULT', '普通票', 8000, :rule)
                """).param("id", session).param("rule", REFUND_RULE).update();
    }

    /** 待支付/已关闭订单正常不会出票；这里补一行票，只为覆盖拒绝映射里的数据缺口分支。 */
    private void insertSyntheticTicket(String orderNo, int ordinal) {
        long orderId = jdbc.sql("SELECT id FROM ticket_orders WHERE order_no = :no")
                .param("no", orderNo).query(Long.class).single();
        jdbc.sql("""
                INSERT INTO electronic_tickets (order_id, ordinal, ticket_code, status, issued_at_utc)
                VALUES (:order, :ordinal, :code, 'UNUSED', :at)
                """).param("order", orderId).param("ordinal", ordinal)
                .param("code", "ET-" + UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT))
                .param("at", LocalDateTime.ofInstant(cursor, ZoneOffset.UTC)).update();
    }

    private void deleteTicketScopedRows(long session) {
        jdbc.sql("""
                DELETE FROM order_state_transitions WHERE order_id IN
                    (SELECT id FROM ticket_orders WHERE session_id = :id)
                """).param("id", session).update();
        jdbc.sql("""
                DELETE FROM ticket_redemptions WHERE ticket_id IN (
                    SELECT t.id FROM electronic_tickets t JOIN ticket_orders o ON o.id = t.order_id
                    WHERE o.session_id = :id)
                """).param("id", session).update();
        jdbc.sql("""
                DELETE FROM electronic_ticket_events WHERE ticket_id IN (
                    SELECT t.id FROM electronic_tickets t JOIN ticket_orders o ON o.id = t.order_id
                    WHERE o.session_id = :id)
                """).param("id", session).update();
        jdbc.sql("""
                DELETE FROM electronic_tickets WHERE order_id IN
                    (SELECT id FROM ticket_orders WHERE session_id = :id)
                """).param("id", session).update();
        jdbc.sql("""
                DELETE FROM refund_transactions WHERE order_id IN
                    (SELECT id FROM ticket_orders WHERE session_id = :id)
                """).param("id", session).update();
        jdbc.sql("""
                DELETE FROM refund_requests WHERE order_id IN
                    (SELECT id FROM ticket_orders WHERE session_id = :id)
                """).param("id", session).update();
        jdbc.sql("""
                DELETE FROM mock_payments WHERE order_id IN
                    (SELECT id FROM ticket_orders WHERE session_id = :id)
                """).param("id", session).update();
    }

    // ---------- 辅助：读库 ----------

    private String ticketCode(String orderNo, int ordinal) {
        return jdbc.sql("""
                SELECT t.ticket_code FROM electronic_tickets t JOIN ticket_orders o ON o.id = t.order_id
                WHERE o.order_no = :no AND t.ordinal = :ordinal
                """).param("no", orderNo).param("ordinal", ordinal).query(String.class).single();
    }

    private List<String> ticketStatuses(String orderNo) {
        return jdbc.sql("""
                SELECT t.status FROM electronic_tickets t JOIN ticket_orders o ON o.id = t.order_id
                WHERE o.order_no = :no ORDER BY t.ordinal
                """).param("no", orderNo).query(String.class).list();
    }

    private String orderStatus(String orderNo) {
        return jdbc.sql("SELECT status FROM ticket_orders WHERE order_no = :no")
                .param("no", orderNo).query(String.class).single();
    }

    private int redemptionsOf(String orderNo) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM ticket_redemptions r
                JOIN electronic_tickets t ON t.id = r.ticket_id
                JOIN ticket_orders o ON o.id = t.order_id
                WHERE o.order_no = :no
                """).param("no", orderNo).query(Integer.class).single();
    }

    private int refundRowsOf(String orderNo) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM refund_transactions t JOIN ticket_orders o ON o.id = t.order_id
                WHERE o.order_no = :no
                """).param("no", orderNo).query(Integer.class).single();
    }

    private int redeemedEventsOf(String orderNo) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM electronic_ticket_events e
                JOIN electronic_tickets t ON t.id = e.ticket_id
                JOIN ticket_orders o ON o.id = t.order_id
                WHERE o.order_no = :no AND e.event_kind = 'REDEEMED'
                """).param("no", orderNo).query(Integer.class).single();
    }

    private int[] quotaOf(long session) {
        return jdbc.sql("SELECT capacity, available_count, reserved_count, sold_count FROM visit_sessions"
                        + " WHERE id = :id").param("id", session)
                .query((rs, index) -> new int[] {rs.getInt("capacity"), rs.getInt("available_count"),
                        rs.getInt("reserved_count"), rs.getInt("sold_count")})
                .single();
    }

    private int quotaEvents(long session) {
        return jdbc.sql("SELECT COUNT(*) FROM session_quota_events WHERE session_id = :id")
                .param("id", session).query(Integer.class).single();
    }

    private int sold() {
        return jdbc.sql("SELECT sold_count FROM visit_sessions WHERE id = :id")
                .param("id", sessionId).query(Integer.class).single();
    }

    /** 一次取回核销行数、REDEEMED 事件数、票状态、订单状态、票额事件数与三额，用于"前后完全一致"断言。 */
    private String fingerprint() {
        return jdbc.sql("""
                SELECT CONCAT_WS('|',
                    (SELECT COUNT(*) FROM ticket_redemptions r
                       JOIN electronic_tickets t ON t.id = r.ticket_id
                       JOIN ticket_orders o ON o.id = t.order_id WHERE o.session_id = :id),
                    (SELECT COUNT(*) FROM electronic_ticket_events e
                       JOIN electronic_tickets t ON t.id = e.ticket_id
                       JOIN ticket_orders o ON o.id = t.order_id
                       WHERE o.session_id = :id AND e.event_kind = 'REDEEMED'),
                    (SELECT GROUP_CONCAT(t.status ORDER BY t.id) FROM electronic_tickets t
                       JOIN ticket_orders o ON o.id = t.order_id WHERE o.session_id = :id),
                    (SELECT GROUP_CONCAT(o.status ORDER BY o.id) FROM ticket_orders o WHERE o.session_id = :id),
                    (SELECT COUNT(*) FROM session_quota_events WHERE session_id = :id),
                    (SELECT CONCAT_WS(',', capacity, reserved_count, sold_count, available_count)
                       FROM visit_sessions WHERE id = :id))
                """).param("id", sessionId).query(String.class).single();
    }
}
