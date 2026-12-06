package cn.edu.sunshine.ticketbooking.order;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * M3.1 定向回归：{@code order_state_transitions.recorded_at_utc} 必须是数据库 UTC 时刻。
 *
 * <p>背景：V14 用 {@code DEFAULT CURRENT_TIMESTAMP(6)} 取会话时区时间（本机 SYSTEM=+08:00），
 * 写入值比 {@code UTC_TIMESTAMP(6)} 快 8 小时却标为 UTC。V15 去掉默认值，写入语句显式
 * {@code UTC_TIMESTAMP(6)}（与 V13 {@code ticket_redemptions.recorded_at_utc} 同源）。
 *
 * <p>本用例在一台 +08 的 MySQL 上，对旧实现会因 {@code |recorded_at - UTC_TIMESTAMP|} ≈ 28800 秒而失败；
 * 新实现应落在 120 秒以内，并同时证明写入值不是会话本地时间。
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
class OrderTransitionRecordedAtUtcTest {
    private static final String API = "/api/v1";
    private static final String PASSWORD = "Integration-only-M31-Recorded-42";
    private static final String REFUND_RULE = "场次开始前且整单未核销，可申请整单退票。";
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final Instant BASE = Instant.parse("2031-05-02T00:30:00Z");

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcClient jdbc;
    @Autowired private SessionQuotaCommands quota;
    @MockitoBean private Clock clock;

    private String suffix;
    private String attractionCode;
    private String sessionCode;
    private long attractionId;
    private long sessionId;
    private String username;

    @BeforeEach
    void prepare() throws Exception {
        suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase(Locale.ROOT);
        attractionCode = "M31R-" + suffix;
        sessionCode = "M31RS-" + suffix;
        when(clock.instant()).thenReturn(BASE);

        jdbc.sql("""
                INSERT INTO attractions (code, name, region, description, opening_hours, notice, refund_rule)
                VALUES (:code, 'M3.1 写入时刻测试景区', '测试省', '定向回归', '08:00-18:00', '定向回归', :rule)
                """).param("code", attractionCode).param("rule", REFUND_RULE).update();
        attractionId = jdbc.sql("SELECT id FROM attractions WHERE code = :code")
                .param("code", attractionCode).query(Long.class).single();

        LocalDateTime start = LocalDateTime.of(2031, 5, 2, 10, 0);
        quota.create(new SessionQuotaCommands.NewSession(sessionCode, attractionId, start, start.plusHours(1),
                start.minusMinutes(5), 4, "m31-recorded-fixture"), "M3.1 写入时刻夹具");
        sessionId = jdbc.sql("SELECT id FROM visit_sessions WHERE code = :code")
                .param("code", sessionCode).query(Long.class).single();
        jdbc.sql("""
                INSERT INTO session_ticket_types (session_id, code, name, unit_price_fen, refund_rule)
                VALUES (:id, 'ADULT', '普通票', 8000, :rule)
                """).param("id", sessionId).param("rule", REFUND_RULE).update();
    }

    @AfterEach
    void cleanUp() {
        if (suffix == null) {
            return;
        }
        jdbc.sql("""
                DELETE FROM order_state_transitions WHERE order_id IN
                    (SELECT id FROM ticket_orders WHERE session_id = :id)
                """).param("id", sessionId).update();
        jdbc.sql("DELETE FROM session_quota_events WHERE session_id = :id").param("id", sessionId).update();
        jdbc.sql("DELETE FROM ticket_orders WHERE session_id = :id").param("id", sessionId).update();
        jdbc.sql("DELETE FROM session_ticket_types WHERE session_id = :id").param("id", sessionId).update();
        jdbc.sql("DELETE FROM visit_sessions WHERE id = :id").param("id", sessionId).update();
        jdbc.sql("DELETE FROM attractions WHERE id = :id").param("id", attractionId).update();
        jdbc.sql("""
                DELETE FROM account_sessions WHERE account_id IN (SELECT id FROM accounts WHERE username = :name)
                """).param("name", username).update();
        jdbc.sql("DELETE FROM accounts WHERE username = :name").param("name", username).update();
    }

    @Test
    void recordedAtIsDatabaseUtcAndNotSessionLocalTime() throws Exception {
        // 1) 迁移已到 V15，且列上没有默认值（默认值只能取会话时区，正是本次修正的对象）。
        Integer version = jdbc.sql("""
                SELECT MAX(CAST(version AS UNSIGNED)) FROM flyway_schema_history WHERE success = 1
                """).query(Integer.class).single();
        assertThat(version).as("Flyway 版本应至少到 V15").isGreaterThanOrEqualTo(15);
        Integer columns = jdbc.sql("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'order_state_transitions'
                  AND column_name = 'recorded_at_utc'
                """).query(Integer.class).single();
        Integer withDefault = jdbc.sql("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'order_state_transitions'
                  AND column_name = 'recorded_at_utc' AND column_default IS NOT NULL
                """).query(Integer.class).single();
        assertThat(columns).as("recorded_at_utc 列应存在").isEqualTo(1);
        assertThat(withDefault).as("recorded_at_utc 不应再有 DEFAULT").isZero();

        // 2) 走真实下单链路产生一条 ORDER_CREATED 转换行。
        String token = visitor();
        String orderNo = createOrder(token);
        long orderId = jdbc.sql("SELECT id FROM ticket_orders WHERE order_no = :no")
                .param("no", orderNo).query(Long.class).single();

        Offsets offsets = jdbc.sql("""
                SELECT TIMESTAMPDIFF(SECOND, recorded_at_utc, UTC_TIMESTAMP(6)) AS utc_offset,
                       TIMESTAMPDIFF(SECOND, recorded_at_utc, NOW(6)) AS now_offset,
                       TIMESTAMPDIFF(SECOND, UTC_TIMESTAMP(6), NOW(6)) AS session_offset
                FROM order_state_transitions
                WHERE order_id = :id AND event_kind = 'ORDER_CREATED'
                """).param("id", orderId)
                .query((rs, index) -> new Offsets(rs.getLong("utc_offset"), rs.getLong("now_offset"),
                        rs.getLong("session_offset")))
                .single();

        // 3) 新实现：recorded_at ≈ UTC_TIMESTAMP。旧实现会差整个会话偏移（本机 −28800 秒）。
        assertThat(Math.abs(offsets.utcOffset()))
                .as("recorded_at_utc 与 UTC_TIMESTAMP(6) 的偏差（秒），实际 %s", offsets.utcOffset())
                .isLessThanOrEqualTo(120);

        // 4) 只有在会话时区确实偏离 UTC 时才启用"不是本地时间"的断言：旧实现这里恰好 ≈0。
        if (Math.abs(offsets.sessionOffset()) > 1800) {
            assertThat(Math.abs(offsets.nowOffset()))
                    .as("recorded_at_utc 不应落在会话本地时间 NOW(6)，实际偏差 %s 秒；会话偏移 %s 秒",
                            offsets.nowOffset(), offsets.sessionOffset())
                    .isGreaterThanOrEqualTo(Math.abs(offsets.sessionOffset()) - 120);
        }
    }

    private record Offsets(long utcOffset, long nowOffset, long sessionOffset) { }

    private String visitor() throws Exception {
        username = ("m31r" + suffix.substring(0, 8)).toLowerCase(Locale.ROOT);
        mvc.perform(post(API + "/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("username", username, "password", PASSWORD))));
        var result = mvc.perform(post(API + "/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", username, "password", PASSWORD))))
                .andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        JsonNode body = json.readTree(result.getResponse().getContentAsByteArray());
        return "Bearer " + body.path("token").asText();
    }

    private String createOrder(String token) throws Exception {
        var result = mvc.perform(post(API + "/orders").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of(
                                "requestId", "m31-recorded-" + suffix.toLowerCase(Locale.ROOT),
                                "sessionCode", sessionCode, "ticketTypeCode", "ADULT", "quantity", 1))))
                .andReturn();
        assertThat(result.getResponse().getStatus()).as("下单应成功").isEqualTo(201);
        return json.readTree(result.getResponse().getContentAsByteArray()).path("orderNo").asText();
    }
}
