package cn.edu.sunshine.ticketbooking.order;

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

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * M5.5 后端正式测试（候选源码，归档位置 server/src/test/java/.../order/）。
 *
 * <p>关注 M5.5 相对 M2.3 的增量：预检返回票序与总数、两票核销进度、复扫、同请求重放与原标识找回、
 * 预检/确认/找回共用一套 API、越权与不可核销状态、旧版请求形状订单、核销不改动库存流水。
 * 既有 M2.3 的 13 项继续覆盖其余分支，不在此重复。
 *
 * <p>隔离：只指向 ticket_booking_test（默认 3306，可用 TICKET_M55_DB_PORT 指向本轮专用实例）。
 * 夹具前缀 m55-，@AfterEach 只清理本方法产生的行。时钟由 @MockitoBean Clock 驱动。
 *
 * <p>预检新增字段严格断言 Preview.ordinal 与 Preview.ticketCount（二者必须存在且为整数），不接受别名。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:mysql://127.0.0.1:${TICKET_M55_DB_PORT:3306}/ticket_booking_test",
        "ticketing.close.scan-enabled=false",
        "ticketing.refund.scan-enabled=false",
        "ticketing.refund.injection=NONE",
        "TICKET_ADMIN_USERNAME=m55_it_admin",
        "TICKET_ADMIN_PASSWORD=Integration-only-M55-Admin-42"
})
@AutoConfigureMockMvc
@ActiveProfiles("local")
@EnabledIfEnvironmentVariable(named = "TICKET_BOOKING_VERIFY_DB", matches = "true")
class M55RedemptionPreviewIntegrationTest {
    private static final String API = "/api/v1";
    private static final String ADMIN_USERNAME = "m55_it_admin";
    private static final String ADMIN_PASSWORD = "Integration-only-M55-Admin-42";
    private static final String TOURIST_PASSWORD = "Integration-only-M55-Tourist-42";
    private static final String CHECKER_PASSWORD = "Integration-only-M55-Checker-42";
    private static final String REFUND_RULE = "场次开始前且整单未核销，可申请整单退票。";

    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final LocalDateTime SESSION_START = LocalDateTime.of(2031, 5, 2, 10, 0);
    private static final LocalDateTime SESSION_END = LocalDateTime.of(2031, 5, 2, 11, 0);
    private static final Instant START = SESSION_START.atZone(BEIJING).toInstant();
    private static final Instant END = SESSION_END.atZone(BEIJING).toInstant();
    /** 北京 2031-05-02 08:30。 */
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
        assertThat(jdbc.sql("SELECT DATABASE()").query(String.class).single())
                .as("M5.5 集成测试只能运行在隔离库").isEqualTo("ticket_booking_test");
        suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase(Locale.ROOT);
        attractionCode = "M55A-" + suffix;
        otherAttractionCode = "M55B-" + suffix;
        sessionCode = "M55S-" + suffix;
        moveTo(BASE);
        attractionId = insertAttraction(attractionCode, "M5.5 核销测试景区");
        insertAttraction(otherAttractionCode, "M5.5 越权测试景区");
        sessionId = createSession(sessionCode, attractionId, SESSION_START, SESSION_END, 20);
        ticketType(sessionId);
        moveTo(BASE);
    }

    @AfterEach
    void cleanUp() {
        if (suffix == null) return;
        String prefix = "m55-" + suffix.toLowerCase(Locale.ROOT) + "%";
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

    // ---------- 1. 票序与总数 ----------

    @Test
    void previewReportsTicketOrderAndTotalWithoutWriting() throws Exception {
        String tourist = visitor("ord");
        String checker = checker("ord", List.of(attractionCode));
        String orderNo = paidOrder(tourist, "ord", 2);
        moveTo(START.plusSeconds(5));
        String before = fingerprint();

        Call first = preview(checker, ticketCode(orderNo, 1));
        Call second = preview(checker, ticketCode(orderNo, 2));

        assertThat(first.status()).isEqualTo(200);
        assertThat(second.status()).isEqualTo(200);
        assertThat(first.body().path("canConfirm").asBoolean()).isTrue();
        assertThat(second.body().path("canConfirm").asBoolean()).isTrue();
        assertThat(first.body().path("orderNo").asText()).isEqualTo(orderNo);
        assertThat(first.body().path("ticketStatus").asText()).isEqualTo("UNUSED");
        assertThat(strictInt(first.body(), "ordinal")).as("预检票序，响应体 " + first.body()).isEqualTo(1);
        assertThat(strictInt(second.body(), "ordinal")).as("预检票序，响应体 " + second.body()).isEqualTo(2);
        assertThat(strictInt(first.body(), "ticketCount")).as("预检票数，响应体 " + first.body()).isEqualTo(2);
        assertThat(strictInt(second.body(), "ticketCount")).as("预检票数，响应体 " + second.body()).isEqualTo(2);
        assertThat(first.body().path("ticketCode").asText()).isEqualTo(ticketCode(orderNo, 1));

        assertThat(fingerprint()).as("预检不得写库").isEqualTo(before);
    }

    // ---------- 2. 两票核销、复扫 ----------

    @Test
    void redeemsTwoTicketsWithProgressAndBlocksRescan() throws Exception {
        String tourist = visitor("two");
        String checker = checker("two", List.of(attractionCode));
        String orderNo = paidOrder(tourist, "two", 2);
        moveTo(START.plusSeconds(5));
        String before = fingerprint();

        Call first = confirm(checker, ticketCode(orderNo, 1), requestId("two-1"));
        assertCode(first, 201, null);
        assertThat(first.body().path("usedCount").asInt()).isEqualTo(1);
        assertThat(first.body().path("ticketCount").asInt()).isEqualTo(2);
        assertThat(first.body().path("replayed").asBoolean(false)).isFalse();
        assertThat(ticketStatuses(orderNo)).containsExactly("USED", "UNUSED");
        assertThat(redemptionsOf(orderNo)).isEqualTo(1);

        Call second = confirm(checker, ticketCode(orderNo, 2), requestId("two-2"));
        assertCode(second, 201, null);
        assertThat(second.body().path("usedCount").asInt()).isEqualTo(2);
        assertThat(second.body().path("ticketCount").asInt()).isEqualTo(2);
        assertThat(ticketStatuses(orderNo)).containsExactly("USED", "USED");
        assertThat(redemptionsOf(orderNo)).isEqualTo(2);

        // 复扫第 1 张：预检拒绝 + 确认拒绝 + 无新增凭证/事件
        Call againPreview = preview(checker, ticketCode(orderNo, 1));
        assertCode(againPreview, 200, null);
        assertThat(againPreview.body().path("canConfirm").asBoolean()).isFalse();
        assertThat(againPreview.body().path("code").asText()).isEqualTo("TICKET_ALREADY_USED");
        Call again = confirm(checker, ticketCode(orderNo, 1), requestId("two-again"));
        assertCode(again, 409, "TICKET_ALREADY_USED");

        assertThat(redemptionsOf(orderNo)).isEqualTo(2);
        assertThat(redeemedEventsOf(orderNo)).isEqualTo(2);
        // 只多出两条 REDEEMED 事件，不触碰票额、票额流水、订单状态和关闭记录
        assertThat(quotaOf(sessionId)).containsExactly(20, 18, 0, 2);
        assertThat(quotaEvents(sessionId)).isEqualTo(quotaEventsOfFingerprint(before));
        assertThat(orderStatus(orderNo)).isEqualTo("PAID");
    }

    // ---------- 3. 重放与原标识找回 ----------

    @Test
    void replaysSameRequestAndRecoversReceiptByRequestId() throws Exception {
        String tourist = visitor("rep");
        String checker = checker("rep", List.of(attractionCode));
        String otherChecker = checker("rep2", List.of(attractionCode));
        String orderNo = paidOrder(tourist, "rep", 2);
        moveTo(START.plusSeconds(5));
        String code = ticketCode(orderNo, 1);

        Call first = confirm(checker, code, requestId("rep-1"));
        assertCode(first, 201, null);
        String redemptionNo = first.body().path("redemptionNo").asText();
        assertThat(redemptionNo).isNotBlank();

        Call replay = confirm(checker, code, requestId("rep-1"));
        assertThat(replay.status()).isEqualTo(200);
        assertThat(replay.body().path("replayed").asBoolean()).isTrue();
        assertThat(replay.body().path("redemptionNo").asText()).isEqualTo(redemptionNo);
        assertThat(replay.body().path("usedCount").asInt()).isEqualTo(1);
        assertThat(redemptionsOf(orderNo)).isEqualTo(1);

        // 同请求号换票：冲突，不写第二张
        assertCode(confirm(checker, ticketCode(orderNo, 2), requestId("rep-1")), 409, "REQUEST_CONFLICT");
        assertThat(ticketStatuses(orderNo)).containsExactly("USED", "UNUSED");

        // 原标识找回：本人 200 原凭证，另一位核销员 404，未知请求 404
        Call found = byRequest(checker, requestId("rep-1"));
        assertThat(found.status()).isEqualTo(200);
        assertThat(found.body().path("redemptionNo").asText()).isEqualTo(redemptionNo);
        assertThat(byRequest(otherChecker, requestId("rep-1")).status()).isEqualTo(404);
        assertThat(byRequest(checker, requestId("rep-unknown")).status()).isEqualTo(404);

        // 私有响应禁止缓存
        mvc.perform(post(API + "/checker/redemptions/confirm").header("Authorization", checker)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("ticketCode", code, "requestId", requestId("rep-1")))))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .header().string("Cache-Control", "no-store"));
        mvc.perform(post(API + "/checker/redemptions/preview").header("Authorization", checker)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("ticketCode", code))))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .header().string("Cache-Control", "no-store"));
    }

    // ---------- 4. 共用 API：请求体只带票码 / 原标识 ----------

    @Test
    void allThreeEntrySourcesShareOneContract() throws Exception {
        String tourist = visitor("src");
        String checker = checker("src", List.of(attractionCode));
        String orderNo = paidOrder(tourist, "src", 2);
        moveTo(START.plusSeconds(5));

        // 手输、图片、摄像头在核销台只是 ticketCode 的三个来源，进入后端时请求体相同。
        // 附加的客户端来源标记不得改变判定，也不得被写入凭证。
        String manualCode = ticketCode(orderNo, 1);
        String imageCode = ticketCode(orderNo, 2);
        Call manual = previewWithSource(checker, manualCode, "manual");
        Call image = previewWithSource(checker, imageCode, "image");
        assertThat(manual.status()).isEqualTo(200);
        assertThat(image.status()).isEqualTo(200);
        assertThat(manual.body().path("canConfirm").asBoolean()).isTrue();
        assertThat(image.body().path("canConfirm").asBoolean()).isTrue();

        Call confirmManual = confirm(checker, manualCode, requestId("src-1"));
        assertCode(confirmManual, 201, null);
        Call replayWithSource = confirmWithSource(checker, manualCode, requestId("src-1"), "camera");
        assertThat(replayWithSource.status()).isEqualTo(200);
        assertThat(replayWithSource.body().path("redemptionNo").asText())
                .isEqualTo(confirmManual.body().path("redemptionNo").asText());
        assertThat(redemptionsOf(orderNo)).isEqualTo(1);
    }

    // ---------- 5. 越权与角色 ----------

    @Test
    void rejectsUnauthorizedRolesAndUngrantedAttraction() throws Exception {
        String tourist = visitor("auth");
        String otherChecker = checker("auth", List.of(otherAttractionCode));
        String orderNo = paidOrder(tourist, "auth", 2);
        String code = ticketCode(orderNo, 1);
        moveTo(START.plusSeconds(5));
        String before = fingerprint();

        assertCode(preview(otherChecker, code), 403, "ATTRACTION_NOT_AUTHORIZED");
        assertCode(confirm(otherChecker, code, requestId("auth-other")), 403, "ATTRACTION_NOT_AUTHORIZED");
        assertCode(preview(tourist, code), 403, "FORBIDDEN");
        assertCode(confirm(tourist, code, requestId("auth-tourist")), 403, "FORBIDDEN");
        assertCode(confirm(admin(), code, requestId("auth-admin")), 403, "FORBIDDEN");
        assertThat(byRequest(otherChecker, requestId("auth-other")).status()).isEqualTo(404);

        assertThat(fingerprint()).as("越权请求不得写库").isEqualTo(before);
    }

    // ---------- 6. 未开场与截止 ----------

    @Test
    void enforcesSessionWindowBoundaries() throws Exception {
        String tourist = visitor("win");
        String checker = checker("win", List.of(attractionCode));
        // 两个订单都在截售前建好；时间只能往前拨，不能回到截售前补单
        String orderNo = paidOrder(tourist, "win", 2);
        String order2 = paidOrder(tourist, "win2", 2);
        String one = ticketCode(orderNo, 1), two = ticketCode(orderNo, 2);

        moveTo(START.minusNanos(1000));
        Call early = preview(checker, one);
        assertThat(early.body().path("canConfirm").asBoolean()).isFalse();
        assertThat(early.body().path("code").asText()).isEqualTo("SESSION_NOT_STARTED");
        assertCode(confirm(checker, one, requestId("win-early")), 409, "SESSION_NOT_STARTED");
        assertThat(redemptionsOf(orderNo)).isZero();

        moveTo(START);
        assertCode(confirm(checker, one, requestId("win-start")), 201, null);

        moveTo(END.minusNanos(1000));
        assertCode(confirm(checker, two, requestId("win-last")), 201, null);

        // 结束当刻（左闭右开）拒绝
        moveTo(END);
        assertThat(preview(checker, ticketCode(order2, 1)).body().path("code").asText())
                .isEqualTo("SESSION_ENDED");
        assertCode(confirm(checker, ticketCode(order2, 1), requestId("win-end")), 409, "SESSION_ENDED");
        assertThat(redemptionsOf(order2)).isZero();
    }

    // ---------- 7. 闭园与退票冻结 ----------

    @Test
    void rejectsClosedAttractionAndRefundFrozenTickets() throws Exception {
        String tourist = visitor("clo");
        String checker = checker("clo", List.of(attractionCode));
        String closedOrder = paidOrder(tourist, "clo", 2);
        String frozenOrder = paidOrder(tourist, "frz", 2);
        applyRefund(tourist, frozenOrder, requestId("frz-apply"));

        // 闭园覆盖开场后 10–25 分钟；开场即用票不受影响，进入闭园区间才拒绝
        restrict(1, "TEMPORARY_CLOSURE", 10, 25);
        moveTo(START.plusSeconds(5));
        assertCode(confirm(checker, ticketCode(closedOrder, 1), requestId("clo-before")), 201, null);
        assertCode(confirm(checker, ticketCode(frozenOrder, 1), requestId("frz-1")), 409, "REFUND_FROZEN");

        moveTo(START.plusSeconds(600));
        Call closedPreview = preview(checker, ticketCode(closedOrder, 2));
        assertThat(closedPreview.body().path("canConfirm").asBoolean()).isFalse();
        assertThat(closedPreview.body().path("code").asText()).isEqualTo("TEMPORARY_CLOSURE");
        assertCode(confirm(checker, ticketCode(closedOrder, 2), requestId("clo-blocked")), 409, "TEMPORARY_CLOSURE");

        // 仅暂停销售不阻止入园
        restrict(2, "SALES_PAUSE", 0, 55);
        moveTo(START.plusSeconds(1800));
        assertCode(confirm(checker, ticketCode(closedOrder, 2), requestId("clo-after")), 201, null);

        assertThat(redemptionsOf(closedOrder)).isEqualTo(2);
        assertThat(redemptionsOf(frozenOrder)).isZero();
        assertThat(orderStatus(frozenOrder)).isEqualTo("REFUND_REVIEWING");
        assertThat(quotaOf(sessionId)).containsExactly(20, 16, 0, 4);
    }

    // ---------- 8. 旧版订单与票面字段对齐 ----------

    @Test
    void legacyOrderIssuanceAgreesWithPreviewAndKeepsOldShape() throws Exception {
        String tourist = visitor("leg");
        String checker = checker("leg", List.of(attractionCode));
        // 不带 expectedUnitPriceFen / expectedPolicyCode 的旧版下单请求，模拟升级前客户端生成的订单
        String orderNo = paidOrder(tourist, "leg", 2);
        moveTo(START.plusSeconds(5));

        Call issuance = call(get(API + "/orders/{no}/issuance", orderNo).header("Authorization", tourist));
        assertThat(issuance.status()).isEqualTo(200);
        JsonNode tickets = issuance.body().path("tickets");
        assertThat(tickets.size()).isEqualTo(2);
        for (int i = 0; i < 2; i++) {
            JsonNode t = tickets.get(i);
            // 兼容形状仍在，旧客户端不改也能出票；新字段按票序给出
            assertThat(t.path("ticketCode").asText()).startsWith("ET-");
            assertThat(t.path("ordinal").asInt()).isEqualTo(i + 1);
            assertThat(t.path("canDisplayCode").asBoolean()).isTrue();
            assertThat(t.path("canRedeem").asBoolean()).isTrue();
            Call p = preview(checker, t.path("ticketCode").asText());
            assertThat(p.status()).isEqualTo(200);
            assertThat(strictInt(p.body(), "ordinal")).isEqualTo(i + 1);
            assertThat(strictInt(p.body(), "ticketCount")).isEqualTo(2);
        }

        // 旧单的票据、支付与状态不被改写，核销只多出凭证和事件
        assertThat(orderStatus(orderNo)).isEqualTo("PAID");
        assertCode(confirm(checker, tickets.get(0).path("ticketCode").asText(), requestId("leg-1")), 201, null);
        assertThat(redemptionsOf(orderNo)).isEqualTo(1);
        assertThat(quotaOf(sessionId)).containsExactly(20, 18, 0, 2);
    }

    // ---------- 辅助：HTTP ----------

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

    private Call confirmWithSource(String token, String ticketCode, String requestId, String source) throws Exception {
        return call(post(API + "/checker/redemptions/confirm").header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("ticketCode", ticketCode,
                        "requestId", requestId, "source", source))));
    }

    private Call preview(String token, String ticketCode) throws Exception {
        return call(post(API + "/checker/redemptions/preview").header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("ticketCode", ticketCode))));
    }

    private Call previewWithSource(String token, String ticketCode, String source) throws Exception {
        return call(post(API + "/checker/redemptions/preview").header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("ticketCode", ticketCode, "source", source))));
    }

    private Call byRequest(String token, String requestId) throws Exception {
        return call(get(API + "/checker/redemptions/by-request/{id}", requestId).header("Authorization", token));
    }

    // ---------- 辅助：预检字段（严格） ----------

    /** 只接受约定的字段名：必须是整数，缺失、null、浮点或字符串都失败。 */
    private static int strictInt(JsonNode body, String field) {
        JsonNode value = body.get(field);
        assertThat(value).as("预检缺少字段 " + field + "，响应体 " + body).isNotNull();
        assertThat(value.isIntegralNumber()).as(field + " 应为整数，响应体 " + body).isTrue();
        return value.asInt();
    }

    // ---------- 辅助：账号与订单 ----------

    private String admin() throws Exception {
        if (adminToken == null) adminToken = login("/admin/auth/login", ADMIN_USERNAME, ADMIN_PASSWORD);
        return adminToken;
    }

    private String visitor(String role) throws Exception {
        String username = ("m55v" + suffix.substring(0, 8) + role).toLowerCase(Locale.ROOT);
        usernames.add(username);
        mvc.perform(post(API + "/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", username, "password", TOURIST_PASSWORD))))
                .andExpect(status().isCreated());
        return login("/auth/login", username, TOURIST_PASSWORD);
    }

    private String checker(String role, List<String> codes) throws Exception {
        String username = ("m55c" + suffix.substring(0, 8) + role).toLowerCase(Locale.ROOT);
        usernames.add(username);
        mvc.perform(post(API + "/admin/checkers").header("Authorization", admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", requestId("checker-" + role),
                                "username", username, "password", CHECKER_PASSWORD, "attractionCodes", codes))))
                .andExpect(status().isCreated());
        return login("/checker/auth/login", username, CHECKER_PASSWORD);
    }

    private String login(String endpoint, String username, String password) throws Exception {
        MvcResult result = mvc.perform(post(API + endpoint).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", username, "password", password))))
                .andExpect(status().isOk()).andReturn();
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

    // ---------- 辅助：断言与时钟 ----------

    private void assertCode(Call call, int expectedStatus, String expectedCode) {
        assertThat(call.status()).as("HTTP 状态，响应体 " + call.body()).isEqualTo(expectedStatus);
        if (expectedCode != null) {
            assertThat(call.body().path("code").asText()).as("错误码，响应体 " + call.body()).isEqualTo(expectedCode);
        }
    }

    private void moveTo(Instant instant) {
        cursor = instant;
        when(clock.instant()).thenReturn(cursor);
    }

    private void advance(long seconds) {
        moveTo(cursor.plusSeconds(seconds));
    }

    private String requestId(String tag) {
        return "m55-" + suffix.toLowerCase(Locale.ROOT) + "-" + tag;
    }

    // ---------- 辅助：夹具 ----------

    private void restrict(int version, String kind, int fromMinute, int toMinute) {
        jdbc.sql("""
                INSERT INTO attraction_closures(attraction_id,kind,starts_at,ends_at,published_at_utc,reason,notice,version)
                VALUES(?,?,?,?,'2031-05-02 00:00:00','测试','测试',?)
                """).params(attractionId, kind, SESSION_START.plusMinutes(fromMinute),
                SESSION_START.plusMinutes(toMinute), version).update();
    }

    private long insertAttraction(String code, String name) {
        jdbc.sql("""
                INSERT INTO attractions (code, name, region, description, opening_hours, notice, refund_rule)
                VALUES (:code, :name, '测试省核销市', '核销集成测试', '08:00-18:00', '核销集成测试公告', :rule)
                """).param("code", code).param("name", name).param("rule", REFUND_RULE).update();
        long id = jdbc.sql("SELECT id FROM attractions WHERE code = :code").param("code", code)
                .query(Long.class).single();
        attractionIds.add(id);
        return id;
    }

    private long createSession(String code, long attraction, LocalDateTime startsAt, LocalDateTime endsAt,
                               int capacity) {
        quota.create(new SessionQuotaCommands.NewSession(code, attraction, startsAt, endsAt,
                startsAt.minusMinutes(5), capacity, "m55-fixture"), "M5.5 核销夹具");
        long id = jdbc.sql("SELECT id FROM visit_sessions WHERE code = :code").param("code", code)
                .query(Long.class).single();
        sessionIds.add(id);
        return id;
    }

    private void ticketType(long session) {
        jdbc.sql("""
                INSERT INTO session_ticket_types (session_id, code, name, unit_price_fen, refund_rule)
                VALUES (:id, 'ADULT', '普通票', 8000, :rule)
                """).param("id", session).param("rule", REFUND_RULE).update();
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
                        rs.getInt("reserved_count"), rs.getInt("sold_count")}).single();
    }

    private int quotaEvents(long session) {
        return jdbc.sql("SELECT COUNT(*) FROM session_quota_events WHERE session_id = :id")
                .param("id", session).query(Integer.class).single();
    }

    /** 核销行数|REDEEMED 事件数|逐票状态|订单状态|票额事件数|四额。 */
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

    private static int quotaEventsOfFingerprint(String fingerprint) {
        String[] parts = fingerprint.split("\\|", -1);
        return Integer.parseInt(parts[4]);
    }
}
