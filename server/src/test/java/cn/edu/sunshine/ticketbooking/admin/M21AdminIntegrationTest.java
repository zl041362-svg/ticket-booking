package cn.edu.sunshine.ticketbooking.admin;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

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
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:mysql://127.0.0.1:3306/ticket_booking_test",
        "ticketing.close.scan-enabled=false",
        "TICKET_ADMIN_USERNAME=m21_it_admin",
        "TICKET_ADMIN_PASSWORD=Integration-only-M21-Admin-42"
})
@AutoConfigureMockMvc
@ActiveProfiles("local")
@EnabledIfEnvironmentVariable(named = "TICKET_BOOKING_VERIFY_DB", matches = "true")
class M21AdminIntegrationTest {
    private static final String API = "/api/v1";
    private static final Instant NOW = Instant.parse("2031-01-01T01:00:00Z");
    private static final String ADMIN_PASSWORD = "Integration-only-M21-Admin-42";
    private static final String CHECKER_PASSWORD = "Integration-only-M21-Checker-42";
    private static final String TOURIST_PASSWORD = "Integration-only-M21-Tourist-42";
    private static final String REFUND_RULE = "场次开始前且整单未核销，可申请整单退票。";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcClient jdbc;
    @MockitoBean private Clock clock;

    private String suffix;
    private String attractionA;
    private String attractionB;
    private final List<String> sessions = new ArrayList<>();
    private final List<String> users = new ArrayList<>();
    private final List<String> checkers = new ArrayList<>();
    private final List<String> createdAttractions = new ArrayList<>();

    @BeforeEach
    void prepare() {
        suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase(Locale.ROOT);
        attractionA = "M21A-" + suffix;
        attractionB = "M21B-" + suffix;
        jdbc.sql("""
                INSERT INTO attractions (code, name, region, description, opening_hours, notice, refund_rule)
                VALUES (:a, 'M2.1 主测试景区', '测试省甲市', '主景区介绍', '08:00-18:00', '主景区公告', :rule),
                       (:b, 'M2.1 对照景区', '测试省乙市', '对照景区介绍', '09:00-17:00', '对照景区公告', :rule)
                """).param("a", attractionA).param("b", attractionB).param("rule", REFUND_RULE).update();
        when(clock.instant()).thenReturn(NOW);
    }

    @AfterEach
    void cleanUp() {
        if (suffix == null) {
            return;
        }
        String prefix = "m21-" + suffix.toLowerCase(Locale.ROOT);
        jdbc.sql("DELETE FROM operation_logs WHERE request_id LIKE :prefix")
                .param("prefix", prefix + "%").update();
        for (String code : allAttractions()) {
            jdbc.sql("DELETE FROM attraction_checker_grants WHERE attraction_id IN (SELECT id FROM attractions WHERE code = :code)")
                    .param("code", code).update();
        }
        for (String username : checkers) {
            jdbc.sql("DELETE FROM attraction_checker_grants WHERE account_id IN (SELECT id FROM accounts WHERE username = :name)")
                    .param("name", username).update();
        }
        for (String code : sessions) {
            var id = jdbc.sql("SELECT id FROM visit_sessions WHERE code = :code").param("code", code)
                    .query(Long.class).optional();
            if (id.isEmpty()) {
                continue;
            }
            delete("""
                    DELETE FROM electronic_ticket_events WHERE ticket_id IN (
                        SELECT t.id FROM electronic_tickets t
                        JOIN ticket_orders o ON o.id = t.order_id WHERE o.session_id = :id
                    )
                    """, id.get());
            delete("DELETE FROM electronic_tickets WHERE order_id IN (SELECT id FROM ticket_orders WHERE session_id = :id)", id.get());
            delete("DELETE FROM mock_payments WHERE order_id IN (SELECT id FROM ticket_orders WHERE session_id = :id)", id.get());
            delete("DELETE FROM session_quota_events WHERE session_id = :id", id.get());
            delete("DELETE FROM order_state_transitions WHERE order_id IN (SELECT id FROM ticket_orders WHERE session_id = :id)", id.get());
            delete("DELETE FROM ticket_orders WHERE session_id = :id", id.get());
            delete("DELETE FROM session_ticket_types WHERE session_id = :id", id.get());
            delete("DELETE FROM visit_sessions WHERE id = :id", id.get());
        }
        for (String username : users) {
            jdbc.sql("DELETE FROM account_sessions WHERE account_id IN (SELECT id FROM accounts WHERE username = :name)")
                    .param("name", username).update();
            jdbc.sql("DELETE FROM accounts WHERE username = :name").param("name", username).update();
        }
        for (String username : checkers) {
            jdbc.sql("DELETE FROM account_sessions WHERE account_id IN (SELECT id FROM accounts WHERE username = :name)")
                    .param("name", username).update();
            jdbc.sql("DELETE FROM accounts WHERE username = :name").param("name", username).update();
        }
        for (String code : allAttractions()) {
            jdbc.sql("DELETE FROM attraction_closures WHERE attraction_id IN (SELECT id FROM attractions WHERE code=:code)")
                    .param("code", code).update();
            jdbc.sql("DELETE FROM attractions WHERE code = :code").param("code", code).update();
        }
    }

    private List<String> allAttractions() {
        List<String> codes = new ArrayList<>(List.of(attractionA, attractionB));
        codes.addAll(createdAttractions);
        return codes;
    }

    @Test
    void updatesAttractionAndExposesItThroughThePublicReadApi() throws Exception {
        String token = admin();
        String requestId = "m21-" + suffix.toLowerCase(Locale.ROOT) + "-attr";
        Map<String, Object> body = Map.of(
                "requestId", requestId,
                "name", "M2.1 主测试景区（已更新）",
                "region", "测试省更新市",
                "description", "更新后的介绍",
                "openingHours", "07:30-18:30",
                "notice", "更新后的公告",
                "refundRule", "更新后的退票条件");
        mvc.perform(put(API + "/admin/attractions/{code}", attractionA).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body)))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.openingHours").value("07:30-18:30"))
                .andExpect(jsonPath("$.notice").value("更新后的公告"));

        mvc.perform(get(API + "/attractions/{code}", attractionA))
                .andExpect(status().isOk()).andExpect(jsonPath("$.openingHours").value("07:30-18:30"))
                .andExpect(jsonPath("$.description").value("更新后的介绍"))
                .andExpect(jsonPath("$.refundRule").value("更新后的退票条件"));

        JsonNode page = read(mvc.perform(get(API + "/admin/operation-logs")
                        .header("Authorization", token)
                        .param("entityType", "ATTRACTION").param("entityRef", attractionA))
                .andExpect(status().isOk()).andReturn());
        assertThat(page.path("total").asInt()).isEqualTo(1);
        JsonNode item = page.path("items").path(0);
        assertThat(item.path("action").asText()).isEqualTo("ATTRACTION_UPDATED");
        assertThat(item.path("actor").path("username").asText()).isEqualTo("m21_it_admin");
        assertThat(item.path("reason").isNull()).isTrue();
        assertThat(item.path("requestId").asText()).isEqualTo(requestId);
        assertThat(item.path("before").path("openingHours").asText()).isEqualTo("08:00-18:00");
        assertThat(item.path("after").path("openingHours").asText()).isEqualTo("07:30-18:30");

        mvc.perform(put(API + "/admin/attractions/{code}", attractionA).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.openingHours").value("07:30-18:30"));
        Map<String, Object> changed = new java.util.HashMap<>(body);
        changed.put("notice", "另一个公告");
        mvc.perform(put(API + "/admin/attractions/{code}", attractionA).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(changed)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("REQUEST_CONFLICT"));
        mvc.perform(put(API + "/admin/attractions/{code}", attractionA).header("Authorization", visitor("attr"))
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    void changesTicketPriceOnlyForOrdersCreatedAfterTheChange() throws Exception {
        String token = admin();
        String session = createSession(token, attractionA, "M21S-PRICE-" + suffix, 4);
        String typeRequest = "m21-" + suffix.toLowerCase(Locale.ROOT) + "-type";
        mvc.perform(post(API + "/admin/sessions/{code}/ticket-types", session).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", typeRequest, "code", "ADULT",
                                "name", "普通票", "unitPriceFen", 8000, "refundRule", REFUND_RULE))))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.unitPriceFen").value(8000));

        String buyer = visitor("price");
        byte[] oldOrder = order(buyer, session, "m21-" + suffix.toLowerCase(Locale.ROOT) + "-old", 1)
                .andExpect(status().isCreated()).andExpect(jsonPath("$.totalPriceFen").value(8000))
                .andReturn().getResponse().getContentAsByteArray();
        String oldOrderNo = json.readTree(oldOrder).path("orderNo").asText();

        mvc.perform(put(API + "/admin/sessions/{code}/ticket-types/{type}", session, "ADULT")
                        .header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId",
                                "m21-" + suffix.toLowerCase(Locale.ROOT) + "-price", "name", "普通票",
                                "unitPriceFen", 9000, "refundRule", REFUND_RULE))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.unitPriceFen").value(9000));

        order(buyer, session, "m21-" + suffix.toLowerCase(Locale.ROOT) + "-new", 1)
                .andExpect(status().isCreated()).andExpect(jsonPath("$.totalPriceFen").value(9000));
        mvc.perform(get(API + "/orders/{number}", oldOrderNo).header("Authorization", buyer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.unitPriceFen").value(8000))
                .andExpect(jsonPath("$.totalPriceFen").value(8000));
        mvc.perform(get(API + "/sessions/{code}/ticket-types", session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.ticketTypes[0].unitPriceFen").value(9000))
                .andExpect(jsonPath("$.quota.available").value(2));
    }

    @Test
    void enforcesQuotaFloorAndReplaysTheOriginalAdjustment() throws Exception {
        String token = admin();
        String session = createSession(token, attractionA, "M21S-ADJUST-" + suffix, 4);
        String typeRequest = "m21-" + suffix.toLowerCase(Locale.ROOT) + "-adj-type";
        mvc.perform(post(API + "/admin/sessions/{code}/ticket-types", session).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", typeRequest, "code", "ADULT",
                                "name", "普通票", "unitPriceFen", 8000, "refundRule", REFUND_RULE))))
                .andExpect(status().isCreated());
        String buyer = visitor("adjust");
        order(buyer, session, "m21-" + suffix.toLowerCase(Locale.ROOT) + "-reserve", 2)
                .andExpect(status().isCreated());
        int eventsBefore = eventCount(session);
        int logsBefore = logCount(session);

        String adjustRequest = "m21-" + suffix.toLowerCase(Locale.ROOT) + "-adjust";
        when(clock.instant()).thenReturn(NOW.plusSeconds(3600));
        JsonNode result = read(mvc.perform(post(API + "/admin/sessions/{code}/quota-adjustments", session)
                        .header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", adjustRequest, "newCapacity", 2,
                                "reason", "M2.1 验收：降到预留与已售之和"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.sessionCode").value(session))
                .andExpect(jsonPath("$.capacityBefore").value(4)).andExpect(jsonPath("$.capacityAfter").value(2))
                .andExpect(jsonPath("$.delta").value(-2)).andExpect(jsonPath("$.quotaAfter.available").value(0))
                .andExpect(jsonPath("$.quotaAfter.reserved").value(2)).andExpect(jsonPath("$.quotaAfter.sold").value(0))
                .andExpect(jsonPath("$.operator.username").value("m21_it_admin"))
                .andExpect(jsonPath("$.adjustedAt").value("2031-01-01T10:00:00+08:00"))
                .andExpect(jsonPath("$.replayed").value(false)).andReturn());
        assertThat(result.path("requestId").asText()).isEqualTo(adjustRequest);

        mvc.perform(post(API + "/admin/sessions/{code}/quota-adjustments", session)
                        .header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId",
                                "m21-" + suffix.toLowerCase(Locale.ROOT) + "-too-low", "newCapacity", 1,
                                "reason", "再降一张"))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("QUOTA_BELOW_COMMITTED"))
                .andExpect(jsonPath("$.detail").value("新上限 1 低于当前预留 2 与已售 0 之和 2"));
        mvc.perform(post(API + "/admin/sessions/{code}/quota-adjustments", session)
                        .header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId",
                                "m21-" + suffix.toLowerCase(Locale.ROOT) + "-unchanged", "newCapacity", 2,
                                "reason", "上限未变化"))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("QUOTA_UNCHANGED"));
        assertThat(capacity(session)).isEqualTo(2);
        assertThat(eventCount(session)).isEqualTo(eventsBefore + 1);
        assertThat(logCount(session)).isEqualTo(logsBefore + 1);

        mvc.perform(post(API + "/admin/sessions/{code}/quota-adjustments", session)
                        .header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", adjustRequest, "newCapacity", 2,
                                "reason", "M2.1 验收：降到预留与已售之和"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.replayed").value(true))
                .andExpect(jsonPath("$.capacityBefore").value(4)).andExpect(jsonPath("$.capacityAfter").value(2));
        mvc.perform(post(API + "/admin/sessions/{code}/quota-adjustments", session)
                        .header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", adjustRequest, "newCapacity", 3,
                                "reason", "M2.1 验收：降到预留与已售之和"))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("REQUEST_CONFLICT"));

        JsonNode page = read(mvc.perform(get(API + "/admin/operation-logs")
                        .header("Authorization", token)
                        .param("entityType", "VISIT_SESSION").param("entityRef", session))
                .andExpect(status().isOk()).andReturn());
        assertThat(page.path("total").asInt()).isEqualTo(2);
        JsonNode adjusted = page.path("items").path(0);
        assertThat(adjusted.path("action").asText()).isEqualTo("SESSION_QUOTA_ADJUSTED");
        assertThat(adjusted.path("actor").path("username").asText()).isEqualTo("m21_it_admin");
        assertThat(adjusted.path("reason").asText()).isEqualTo("M2.1 验收：降到预留与已售之和");
        assertThat(adjusted.path("before").path("capacity").asInt()).isEqualTo(4);
        assertThat(adjusted.path("after").path("capacity").asInt()).isEqualTo(2);
        assertThat(adjusted.path("occurredAt").asText()).isEqualTo("2031-01-01T10:00:00+08:00");

        mvc.perform(get(API + "/admin/operation-logs").header("Authorization", token)
                        .param("attractionCode", attractionA)
                        .param("from", "2031-01-01T09:30:00+08:00")
                        .param("to", "2031-01-01T10:30:00+08:00"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
        mvc.perform(get(API + "/admin/operation-logs").header("Authorization", token)
                        .param("entityType", "VISIT_SESSION").param("entityRef", session)
                        .param("from", "2031-01-02T00:00:00+08:00"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
    }

    @Test
    void restrictsCheckersToTheirGrantedAttractions() throws Exception {
        String token = admin();
        String session = createSession(token, attractionA, "M21S-CHECK-" + suffix, 6);
        String checkerA = "m21c" + suffix.substring(0, 8).toLowerCase(Locale.ROOT);
        String checkerB = "m21d" + suffix.substring(0, 8).toLowerCase(Locale.ROOT);
        checkers.add(checkerA);
        checkers.add(checkerB);
        String createA = "m21-" + suffix.toLowerCase(Locale.ROOT) + "-checker-a";
        String createB = "m21-" + suffix.toLowerCase(Locale.ROOT) + "-checker-b";
        createChecker(token, createA, checkerA, List.of(attractionA))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.role").value("CHECKER"))
                .andExpect(jsonPath("$.attractionCodes[0]").value(attractionA));
        createChecker(token, createB, checkerB, List.of(attractionB)).andExpect(status().isCreated());

        String checkerToken = login("/checker/auth/login", checkerA, CHECKER_PASSWORD);
        JsonNode attractions = read(mvc.perform(get(API + "/checker/attractions").header("Authorization", checkerToken))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn());
        assertThat(attractions.path("username").asText()).isEqualTo(checkerA);
        assertThat(attractions.path("attractions").size()).isEqualTo(1);
        assertThat(attractions.path("attractions").path(0).path("code").asText()).isEqualTo(attractionA);
        assertThat(attractions.path("attractions").path(0).path("sessions").path(0).path("quota").path("capacity").asInt())
                .isEqualTo(6);

        mvc.perform(get(API + "/checker/attractions/{code}", attractionB).header("Authorization", checkerToken))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ATTRACTION_NOT_AUTHORIZED"));
        mvc.perform(get(API + "/checker/attractions/{code}", "M21-MISSING-" + suffix)
                .header("Authorization", checkerToken))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
        mvc.perform(get(API + "/checker/attractions").header("Authorization", token))
                .andExpect(status().isForbidden());
        mvc.perform(get(API + "/checker/attractions").header("Authorization", visitor("checker")))
                .andExpect(status().isForbidden());
        mvc.perform(get(API + "/admin/checkers").header("Authorization", checkerToken))
                .andExpect(status().isForbidden());
        mvc.perform(post(API + "/admin/checkers").header("Authorization", checkerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", "m21-" + suffix.toLowerCase(Locale.ROOT)
                                + "-forbidden", "username", "m21f" + suffix.substring(0, 8).toLowerCase(Locale.ROOT),
                                "password", CHECKER_PASSWORD, "attractionCodes", List.of(attractionA)))))
                .andExpect(status().isForbidden());
        mvc.perform(post(API + "/checker/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", "m21_it_admin", "password", ADMIN_PASSWORD))))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(API + "/admin/checkers").header("Authorization", token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.checkers").isArray());

        String invalidChecker = "m21e" + suffix.substring(0, 8).toLowerCase(Locale.ROOT);
        checkers.add(invalidChecker);
        createChecker(token, "m21-" + suffix.toLowerCase(Locale.ROOT) + "-checker-invalid",
                invalidChecker, List.of("M21-MISSING-" + suffix))
                .andExpect(status().isNotFound());
        assertThat(accountCount(invalidChecker)).isZero();

        mvc.perform(get(API + "/attractions/{code}", attractionB))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(attractionB));

        createChecker(token, createA, checkerA, List.of(attractionA))
                .andExpect(status().isOk()).andExpect(jsonPath("$.replayed").value(true));
        createChecker(token, "m21-" + suffix.toLowerCase(Locale.ROOT) + "-checker-dup", checkerA, List.of(attractionA))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("USERNAME_TAKEN"));

        mvc.perform(put(API + "/admin/checkers/{username}/attractions", checkerA).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId",
                                "m21-" + suffix.toLowerCase(Locale.ROOT) + "-grant-empty",
                                "attractionCodes", List.of(), "reason", "M2.1 验收：撤销授权"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.changed").value(true))
                .andExpect(jsonPath("$.attractionCodes").isEmpty());
        mvc.perform(get(API + "/checker/attractions").header("Authorization", checkerToken))
                .andExpect(status().isOk()).andExpect(jsonPath("$.attractions").isEmpty());
        mvc.perform(get(API + "/checker/attractions/{code}", attractionA).header("Authorization", checkerToken))
                .andExpect(status().isForbidden());

        String logJson = jdbc.sql("""
                SELECT after_value FROM operation_logs WHERE action = 'CHECKER_CREATED' AND entity_ref = :username
                """).param("username", checkerA).query(String.class).single();
        assertThat(logJson).doesNotContain(CHECKER_PASSWORD);
        assertThat(logJson).doesNotContain("password");
    }

    @Test
    void updateAttractionReplayKeepsFirstResult() throws Exception {
        String token = admin();
        String firstRequest = prefix() + "-attr-first";
        Map<String, Object> first = attractionBody(firstRequest, "首次公告 A");
        mvc.perform(put(API + "/admin/attractions/{code}", attractionA).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(first)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.replayed").value(false))
                .andExpect(jsonPath("$.notice").value("首次公告 A"));

        Map<String, Object> second = attractionBody(prefix() + "-attr-second", "后续公告 B");
        mvc.perform(put(API + "/admin/attractions/{code}", attractionA).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(second)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.notice").value("后续公告 B"));

        mvc.perform(put(API + "/admin/attractions/{code}", attractionA).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(first)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.replayed").value(true))
                .andExpect(jsonPath("$.notice").value("首次公告 A"));
        mvc.perform(get(API + "/attractions/{code}", attractionA))
                .andExpect(status().isOk()).andExpect(jsonPath("$.notice").value("后续公告 B"));
    }

    @Test
    void createSessionWithInitialTicketTypesIsAtomicAndReplayable() throws Exception {
        String token = admin();
        String code = "M21S-INIT-" + suffix;
        sessions.add(code);
        var adult = Map.of("code", "ADULT", "name", "普通票", "unitPriceFen", 8000,
                "refundPolicyCode", "FULL_REFUND_BEFORE_START");
        var student = Map.of("code", "STUDENT", "name", "学生票", "unitPriceFen", 5000,
                "refundPolicyCode", "NO_REFUND");
        var body = new java.util.HashMap<>(sessionBody(code, attractionA, 6, prefix() + "-initial", "建场及票种"));
        body.put("ticketTypes", List.of(adult, adult));
        mvc.perform(post(API + "/admin/sessions").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body)))
                .andExpect(status().isBadRequest());
        mvc.perform(get(API + "/sessions/{code}", code)).andExpect(status().isNotFound());

        body.put("ticketTypes", List.of(adult, student));
        mvc.perform(post(API + "/admin/sessions").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body)))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.ticketTypes.length()").value(2))
                .andExpect(jsonPath("$.ticketTypes[0].unitPriceFen").value(8000))
                .andExpect(jsonPath("$.ticketTypes[1].refundPolicyCode").value("NO_REFUND"));
        mvc.perform(get(API + "/sessions/{code}/ticket-types", code))
                .andExpect(status().isOk()).andExpect(jsonPath("$.ticketTypes.length()").value(2))
                .andExpect(jsonPath("$.ticketTypes[1].unitPriceFen").value(5000))
                .andExpect(jsonPath("$.quota.available").value(6));
        mvc.perform(post(API + "/admin/sessions").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.replayed").value(true))
                .andExpect(jsonPath("$.ticketTypes.length()").value(2));
        body.put("ticketTypes", List.of(adult));
        mvc.perform(post(API + "/admin/sessions").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("REQUEST_CONFLICT"));
        mvc.perform(get(API + "/sessions/{code}/ticket-types", code))
                .andExpect(status().isOk()).andExpect(jsonPath("$.ticketTypes.length()").value(2));
    }

    @Test
    void createSessionReplayKeepsFirstQuota() throws Exception {
        String token = admin();
        String code = "M21S-REPLAY-" + suffix;
        sessions.add(code);
        String requestId = prefix() + "-session-replay";
        Map<String, Object> body = sessionBody(code, attractionA, 4, requestId, "首次建场");
        JsonNode first = read(mvc.perform(post(API + "/admin/sessions").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body)))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.replayed").value(false))
                .andExpect(jsonPath("$.quota.capacity").value(4))
                .andExpect(jsonPath("$.quota.available").value(4))
                .andExpect(jsonPath("$.quota.reserved").value(0))
                .andExpect(jsonPath("$.quota.sold").value(0)).andReturn());
        String createdAt = first.path("createdAt").asText();

        mvc.perform(post(API + "/admin/sessions/{code}/quota-adjustments", code)
                        .header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", prefix() + "-session-adjust",
                                "newCapacity", 6, "reason", "改变后续余额"))))
                .andExpect(status().isOk());

        mvc.perform(post(API + "/admin/sessions").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.replayed").value(true))
                .andExpect(jsonPath("$.createdAt").value(createdAt))
                .andExpect(jsonPath("$.quota.capacity").value(4))
                .andExpect(jsonPath("$.quota.available").value(4))
                .andExpect(jsonPath("$.quota.reserved").value(0))
                .andExpect(jsonPath("$.quota.sold").value(0));
    }

    @Test
    void updateTicketTypeReplayKeepsFirstPrice() throws Exception {
        String token = admin();
        String session = createSession(token, attractionA, "M21S-TYPE-REPLAY-" + suffix, 4);
        String createRequest = prefix() + "-type-create";
        mvc.perform(post(API + "/admin/sessions/{code}/ticket-types", session).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", createRequest, "code", "ADULT",
                                "name", "普通票", "unitPriceFen", 8000, "refundRule", REFUND_RULE))))
                .andExpect(status().isCreated());

        Map<String, Object> first = Map.of("requestId", prefix() + "-type-first", "name", "普通票",
                "unitPriceFen", 9000, "refundRule", REFUND_RULE);
        mvc.perform(put(API + "/admin/sessions/{code}/ticket-types/{type}", session, "ADULT")
                        .header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(first)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.replayed").value(false))
                .andExpect(jsonPath("$.unitPriceFen").value(9000));
        mvc.perform(put(API + "/admin/sessions/{code}/ticket-types/{type}", session, "ADULT")
                        .header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", prefix() + "-type-second",
                                "name", "普通票", "unitPriceFen", 9500, "refundRule", REFUND_RULE))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.unitPriceFen").value(9500));

        mvc.perform(put(API + "/admin/sessions/{code}/ticket-types/{type}", session, "ADULT")
                        .header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(first)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.replayed").value(true))
                .andExpect(jsonPath("$.unitPriceFen").value(9000));
    }

    @Test
    void createSessionReasonConflict() throws Exception {
        String token = admin();
        String code = "M21S-REASON-" + suffix;
        sessions.add(code);
        String requestId = prefix() + "-session-reason";
        Map<String, Object> first = sessionBody(code, attractionA, 4, requestId, "原因一");
        mvc.perform(post(API + "/admin/sessions").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(first)))
                .andExpect(status().isCreated());
        mvc.perform(post(API + "/admin/sessions").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(sessionBody(code, attractionA, 4, requestId, "原因二"))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("REQUEST_CONFLICT"));
    }

    @Test
    void replaceGrantsReasonConflict() throws Exception {
        String token = admin();
        String checker = "m21g" + suffix.substring(0, 8).toLowerCase(Locale.ROOT);
        checkers.add(checker);
        createChecker(token, prefix() + "-reason-checker", checker, List.of(attractionA))
                .andExpect(status().isCreated());
        String requestId = prefix() + "-grant-reason";
        Map<String, Object> first = Map.of("requestId", requestId,
                "attractionCodes", List.of(attractionA), "reason", "原因一");
        mvc.perform(put(API + "/admin/checkers/{username}/attractions", checker).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(first)))
                .andExpect(status().isOk());
        mvc.perform(put(API + "/admin/checkers/{username}/attractions", checker).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", requestId,
                                "attractionCodes", List.of(attractionA), "reason", "原因二"))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("REQUEST_CONFLICT"));
    }

    @Test
    void createAttraction() throws Exception {
        String token = admin();
        String code = "M21C-" + suffix;
        createdAttractions.add(code);
        String requestId = prefix() + "-create-attr";
        Map<String, Object> body = attractionCreateBody(requestId, code, "新建景点公告");
        mvc.perform(post(API + "/admin/attractions").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body)))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.replayed").value(false))
                .andExpect(jsonPath("$.sessions").isEmpty());
        mvc.perform(get(API + "/attractions/{code}", code))
                .andExpect(status().isOk()).andExpect(jsonPath("$.notice").value("新建景点公告"))
                .andExpect(jsonPath("$.sessions").isEmpty());

        JsonNode page = read(mvc.perform(get(API + "/admin/operation-logs")
                        .header("Authorization", token)
                        .param("entityType", "ATTRACTION").param("entityRef", code))
                .andExpect(status().isOk()).andReturn());
        assertThat(page.path("total").asInt()).isEqualTo(1);
        JsonNode item = page.path("items").path(0);
        assertThat(item.path("action").asText()).isEqualTo("ATTRACTION_CREATED");
        assertThat(item.path("before").isNull()).isTrue();
        assertThat(item.path("after").path("name").asText()).isEqualTo("M2.1 新建景点");
        assertThat(item.path("after").path("sessions").isEmpty()).isTrue();

        mvc.perform(post(API + "/admin/attractions").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.replayed").value(true));
        mvc.perform(post(API + "/admin/attractions").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(attractionCreateBody(requestId, code, "冲突公告"))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("REQUEST_CONFLICT"));
        mvc.perform(post(API + "/admin/attractions").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(attractionCreateBody(prefix() + "-create-dup",
                                code, "新建景点公告"))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ATTRACTION_CODE_TAKEN"));
    }

    @Test
    void distinguishesSessionCodeAndSlotConflicts() throws Exception {
        String token = admin();
        String code = "M21S-SLOT-" + suffix;
        sessions.add(code);
        Map<String, Object> first = sessionBody(code, attractionA, 4, prefix() + "-slot-first", "占用时段");
        mvc.perform(post(API + "/admin/sessions").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(first)))
                .andExpect(status().isCreated());

        mvc.perform(post(API + "/admin/sessions").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(sessionBody(code, attractionA, 4,
                                prefix() + "-slot-code-dup", "重复编号"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SESSION_CODE_TAKEN"))
                .andExpect(jsonPath("$.detail").value("场次编号已被使用"));

        String otherCode = "M21S-SLOT-B-" + suffix;
        sessions.add(otherCode);
        mvc.perform(post(API + "/admin/sessions").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(sessionBody(otherCode, attractionA, 4,
                                prefix() + "-slot-slot-dup", "同时段另一场"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SESSION_SLOT_TAKEN"))
                .andExpect(jsonPath("$.detail").value("该景点在同一时段已有场次"));
    }

    @Test
    void keepsPublicReadsOpenWithoutAToken() throws Exception {
        String token = admin();
        String session = createSession(token, attractionA, "M21S-PUBLIC-" + suffix, 5);
        mvc.perform(post(API + "/admin/sessions/{code}/ticket-types", session).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId",
                                "m21-" + suffix.toLowerCase(Locale.ROOT) + "-public-type", "code", "ADULT",
                                "name", "普通票", "unitPriceFen", 8000, "refundRule", REFUND_RULE))))
                .andExpect(status().isCreated());

        mvc.perform(get(API + "/attractions")).andExpect(status().isOk());
        mvc.perform(get(API + "/sessions/{code}", session)).andExpect(status().isOk())
                .andExpect(jsonPath("$.quota.available").value(5));
        mvc.perform(get(API + "/sessions/{code}/ticket-types", session)).andExpect(status().isOk())
                .andExpect(jsonPath("$.ticketTypes[0].code").value("ADULT"));
        mvc.perform(get(API + "/admin/checkers")).andExpect(status().isUnauthorized());
        mvc.perform(get(API + "/checker/attractions")).andExpect(status().isUnauthorized());
    }

    private String prefix() {
        return "m21-" + suffix.toLowerCase(Locale.ROOT);
    }

    private Map<String, Object> attractionBody(String requestId, String notice) {
        return Map.of("requestId", requestId, "name", "M2.1 主测试景区",
                "region", "测试省甲市", "description", "主景区介绍", "openingHours", "08:00-18:00",
                "notice", notice, "refundRule", REFUND_RULE);
    }

    private Map<String, Object> attractionCreateBody(String requestId, String code, String notice) {
        return Map.of("requestId", requestId, "code", code, "name", "M2.1 新建景点",
                "region", "测试省新建市", "description", "新建景点介绍", "openingHours", "08:00-18:00",
                "notice", notice, "refundRule", REFUND_RULE);
    }

    @Test
    void structuredTypesGenerateTermsAndReplayTheOriginalDecision() throws Exception {
        String token = admin();
        String session = createSession(token, attractionA, "M51-" + suffix, 5);
        String path = API + "/admin/sessions/" + session + "/ticket-types";
        var create = Map.of("requestId", prefix() + "-new", "code", "ADULT", "name", "普通票",
                "unitPriceFen", 8000, "refundPolicyCode", "NO_REFUND", "refundRule", "无条件退款");
        mvc.perform(post(path).header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(create)))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.refundRule").value("不可退"));
        mvc.perform(put(path + "/ADULT").header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("requestId", prefix() + "-edit", "name", "普通票",
                                "unitPriceFen", 9000, "refundPolicyCode", "FULL_REFUND_BEFORE_START"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.refundRule").value("开场前且全部未核销可整单全额退"));
        mvc.perform(post(path).header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(create)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.replayed").value(true))
                .andExpect(jsonPath("$.refundPolicyCode").value("NO_REFUND"));
        mvc.perform(get(API + "/sessions/" + session + "/ticket-types"))
                .andExpect(jsonPath("$.ticketTypes[0].refundPolicyCode").value("FULL_REFUND_BEFORE_START"))
                .andExpect(jsonPath("$.ticketTypes[0].unitPriceFen").value(9000));
        mvc.perform(put(path + "/ADULT/refund-policy").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of(
                                "requestId", prefix() + "-rule", "code", "NO_REFUND"))))
                .andExpect(status().isOk());
        mvc.perform(get(API + "/sessions/" + session + "/ticket-types"))
                .andExpect(jsonPath("$.ticketTypes[0].refundRule").value("不可退"));
    }

    @Test
    void singleSessionRejectsPartialOverlapButAllowsTouchingWindows() throws Exception {
        String token = admin();
        jdbc.sql("""
                INSERT INTO attraction_closures(attraction_id,kind,starts_at,ends_at,published_at_utc,reason,notice,version)
                SELECT id,'SALES_PAUSE','2031-03-05 09:59:00','2031-03-05 11:00:00','2030-12-01','测试','测试',1
                FROM attractions WHERE code=?
                """).param(attractionA).update();
        String code = "M51-" + suffix;
        sessions.add(code);
        var create = sessionBody(code, attractionA, 4, prefix() + "-slot", "测试");
        mvc.perform(post(API + "/admin/sessions").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(create)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SALES_PAUSED"));
        jdbc.sql("UPDATE attraction_closures SET starts_at='2031-03-05 10:00:00' WHERE attraction_id=(SELECT id FROM attractions WHERE code=?)")
                .param(attractionA).update();
        mvc.perform(post(API + "/admin/sessions").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(create)))
                .andExpect(status().isCreated());
        var collide = new java.util.HashMap<>(sessionBody(code + "-B", attractionA, 4, prefix() + "-slot2", "测试"));
        collide.put("endsAt", "2031-03-05T09:30:00+08:00");
        mvc.perform(post(API + "/admin/sessions").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(collide)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SESSION_SLOT_TAKEN"));
    }

    private Map<String, Object> sessionBody(String code, String attraction, int capacity,
                                            String requestId, String reason) {
        return Map.of("requestId", requestId, "sessionCode", code, "attractionCode", attraction,
                "startsAt", "2031-03-05T09:00:00+08:00", "endsAt", "2031-03-05T10:00:00+08:00",
                "salesCutoffAt", "2031-03-05T08:55:00+08:00", "capacity", capacity, "reason", reason);
    }

    private String createSession(String token, String attraction, String code, int capacity) throws Exception {
        sessions.add(code);
        mvc.perform(post(API + "/admin/sessions").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of(
                                "requestId", "m21-" + suffix.toLowerCase(Locale.ROOT) + "-session-" + sessions.size(),
                                "sessionCode", code, "attractionCode", attraction,
                                "startsAt", "2031-03-0" + (sessions.size() % 2 + 1) + "T09:00:00+08:00",
                                "endsAt", "2031-03-0" + (sessions.size() % 2 + 1) + "T10:00:00+08:00",
                                "salesCutoffAt", "2031-03-0" + (sessions.size() % 2 + 1) + "T08:55:00+08:00",
                                "capacity", capacity, "reason", "M2.1 集成测试建场"))))
                .andExpect(status().isCreated());
        return code;
    }

    private ResultActions createChecker(String token, String requestId, String username, List<String> codes) throws Exception {
        return mvc.perform(post(API + "/admin/checkers").header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("requestId", requestId, "username", username,
                        "password", CHECKER_PASSWORD, "attractionCodes", codes))));
    }

    private ResultActions order(String token, String session, String requestId, int quantity) throws Exception {
        return mvc.perform(post(API + "/orders").header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("requestId", requestId, "sessionCode", session,
                        "ticketTypeCode", "ADULT", "quantity", quantity))));
    }

    private String admin() throws Exception {
        return login("/admin/auth/login", "m21_it_admin", ADMIN_PASSWORD);
    }

    private String visitor(String role) throws Exception {
        String username = ("m21v" + suffix.substring(0, 8) + role).toLowerCase(Locale.ROOT);
        users.add(username);
        mvc.perform(post(API + "/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", username, "password", TOURIST_PASSWORD))))
                .andExpect(status().isCreated());
        return login("/auth/login", username, TOURIST_PASSWORD);
    }

    private String login(String endpoint, String username, String password) throws Exception {
        MvcResult result = mvc.perform(post(API + endpoint).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", username, "password", password))))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn();
        return "Bearer " + read(result).path("token").asText();
    }

    private JsonNode read(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    private int capacity(String session) {
        return jdbc.sql("SELECT capacity FROM visit_sessions WHERE code = :code")
                .param("code", session).query(Integer.class).single();
    }

    private int eventCount(String session) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM session_quota_events e JOIN visit_sessions s ON s.id = e.session_id
                WHERE s.code = :code
                """).param("code", session).query(Integer.class).single();
    }

    private int accountCount(String username) {
        return jdbc.sql("SELECT COUNT(*) FROM accounts WHERE username = :username")
                .param("username", username).query(Integer.class).single();
    }

    private int logCount(String session) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM operation_logs
                WHERE entity_type = 'VISIT_SESSION' AND entity_ref = :code
                """).param("code", session).query(Integer.class).single();
    }

    private void delete(String sql, long id) {
        jdbc.sql(sql).param("id", id).update();
    }
}
