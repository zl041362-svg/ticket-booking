package cn.edu.sunshine.ticketbooking.order;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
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
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "ticketing.close.scan-enabled=false",
        "spring.datasource.url=jdbc:mysql://127.0.0.1:3306/ticket_booking_test",
        "TICKET_ADMIN_USERNAME=m11_it_admin",
        "TICKET_ADMIN_PASSWORD=Integration-only-Admin-42"
})
@AutoConfigureMockMvc
@ActiveProfiles("local")
@EnabledIfEnvironmentVariable(named = "TICKET_BOOKING_VERIFY_DB", matches = "true")
class TicketOrderIntegrationTest {
    private static final String API = "/api/v1";
    private static final String VISITOR_PASSWORD = "Integration-only-Visitor-42";
    private static final Instant SALE_TIME = Instant.parse("2030-01-01T01:30:00Z");
    private static final Instant OPENING = SALE_TIME.minusSeconds(3600);
    private static final LocalDateTime START = LocalDateTime.parse("2030-01-01T10:00:00");
    private static final String EXPECTED_REFUND = "测试成交退票条件";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcClient jdbc;
    @Autowired private SessionQuotaCommands quota;
    @MockitoBean private Clock clock;

    private final List<String> users = new ArrayList<>();
    private final List<String> sessions = new ArrayList<>();
    private long attraction;
    private String suffix;

    @BeforeEach
    void prepareFixture() {
        suffix = UUID.randomUUID().toString().substring(0, 12).replace("-", "");
        String code = ("QA-BOOK-" + suffix).toUpperCase(Locale.ROOT);
        jdbc.sql("INSERT INTO attractions (code, name) VALUES (:code, '独立测试景区')").param("code", code).update();
        attraction = jdbc.sql("SELECT id FROM attractions WHERE code = :code").param("code", code).query(Long.class).single();
        when(clock.instant()).thenReturn(SALE_TIME);
    }

    @AfterEach
    void removeOwnFixture() {
        for (String code : sessions) {
            var id = jdbc.sql("SELECT id FROM visit_sessions WHERE code = :code").param("code", code)
                    .query(Long.class).optional();
            if (id.isEmpty()) {
                continue;
            }
            delete("DELETE FROM session_quota_events WHERE session_id = :id", id.get());
            delete("""
                    DELETE FROM order_state_transitions WHERE order_id IN
                        (SELECT id FROM ticket_orders WHERE session_id = :id)
                    """, id.get());
            delete("DELETE FROM ticket_orders WHERE session_id = :id", id.get());
            delete("DELETE FROM session_ticket_types WHERE session_id = :id", id.get());
            delete("DELETE FROM visit_sessions WHERE id = :id", id.get());
        }
        if (attraction != 0) {
            delete("DELETE FROM attractions WHERE id = :id", attraction);
        }
        for (String username : users) {
            jdbc.sql("DELETE FROM account_sessions WHERE account_id IN (SELECT id FROM accounts WHERE username = :name)")
                    .param("name", username).update();
            jdbc.sql("DELETE FROM accounts WHERE username = :name").param("name", username).update();
        }
    }

    @Test
    void reservesTwoAndPreservesTheOriginalSnapshotOnReplayAndLookup() throws Exception {
        String session = fixture(6, 8000);
        String token = visitor("buyer");
        mvc.perform(get(API + "/sessions/{code}/ticket-types", session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.quota.available").value(6))
                .andExpect(jsonPath("$.ticketTypes[0].code").value("ADULT"))
                .andExpect(jsonPath("$.ticketTypes[1].unitPriceFen").value(5000));

        MvcResult created = order(token, session, "same-request", "ADULT", 2).andExpect(status().isCreated())
                .andExpect(jsonPath("$.quantity").value(2)).andExpect(jsonPath("$.status").value("PENDING_PAYMENT"))
                .andExpect(jsonPath("$.totalPriceFen").value(16000)).andExpect(jsonPath("$.refundRule").value(EXPECTED_REFUND))
                .andExpect(jsonPath("$.payDeadlineAt").value("2030-01-01T09:45:00+08:00"))
                .andExpect(header().string("Cache-Control", "no-store")).andReturn();
        String orderNo = read(created).path("orderNo").asText();
        assertThat(orderNo).matches("TB-[A-F0-9]{32}");
        assertBalance(session, 4, 2, 1);
        assertThat(jdbc.sql("""
                SELECT COUNT(*) FROM session_quota_events e JOIN ticket_orders o ON o.id = e.order_id
                WHERE o.order_no = :number AND e.session_id = o.session_id AND e.event_kind = 'ORDER_RESERVED'
                """).param("number", orderNo).query(Long.class).single()).isEqualTo(1);

        jdbc.sql("UPDATE session_ticket_types SET unit_price_fen = 9000, refund_rule = '新条件' WHERE session_id = :id AND code = 'ADULT'")
                .param("id", sessionId(session)).update();
        order(token, session, "same-request", "ADULT", 2).andExpect(status().isOk())
                .andExpect(jsonPath("$.orderNo").value(orderNo)).andExpect(jsonPath("$.totalPriceFen").value(16000));
        query(token, "/orders/by-request/same-request").andExpect(status().isOk())
                .andExpect(jsonPath("$.orderNo").value(orderNo)).andExpect(jsonPath("$.refundRule").value(EXPECTED_REFUND));
        order(token, session, "same-request", "ADULT", 1).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REQUEST_CONFLICT"));
        assertBalance(session, 4, 2, 1);
    }

    @Test
    void rejectsInvalidQuantityAndEnforcesExactSaleAndPaymentBoundaries() throws Exception {
        String session = fixture(6, 8000);
        String token = visitor("boundary");
        for (Object invalid : List.of(0, -1, 2.5, 2.0, "2", 2147483648L)) {
            order(token, session, "edge", "ADULT", invalid).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_INPUT"));
        }
        order(token, session, "wrong-type", "UNKNOWN", 1).andExpect(status().isNotFound());
        order(token, session, "too-many", "ADULT", 7).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("QUOTA_INSUFFICIENT"));
        assertBalance(session, 6, 0, 0);

        Instant cutoff = Instant.parse("2030-01-01T01:55:00Z");
        when(clock.instant()).thenReturn(cutoff.minusNanos(1));
        order(token, session, "last-microsecond", "STUDENT", 1).andExpect(status().isCreated())
                .andExpect(jsonPath("$.createdAt").value("2030-01-01T09:54:59.999999+08:00"))
                .andExpect(jsonPath("$.payDeadlineAt").value("2030-01-01T09:55:00+08:00"));
        when(clock.instant()).thenReturn(cutoff);
        order(token, session, "cutoff", "ADULT", 1).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SALES_CLOSED"));
        assertBalance(session, 5, 1, 1);
    }

    @Test
    void isolatesRolesAndRevokesAndExpiresSessions() throws Exception {
        String session = fixture(6, 8000);
        String owner = visitor("owner");
        String other = visitor("other");
        String orderNo = read(order(owner, session, "same", "ADULT", 2).andExpect(status().isCreated()).andReturn())
                .path("orderNo").asText();
        String admin = login("/admin/auth/login", "m11_it_admin", "Integration-only-Admin-42");
        query(admin, "/admin/orders/" + orderNo).andExpect(status().isOk())
                .andExpect(jsonPath("$.totalPriceFen").value(16000));
        query(owner, "/admin/orders/" + orderNo).andExpect(status().isForbidden());
        query(other, "/orders/" + orderNo).andExpect(status().isNotFound());
        query(other, "/orders/by-request/same").andExpect(status().isNotFound());
        query(admin, "/orders/" + orderNo).andExpect(status().isForbidden());
        mvc.perform(post(API + "/auth/logout").header("Authorization", owner)).andExpect(status().isNoContent());
        query(owner, "/orders/" + orderNo).andExpect(status().isUnauthorized());
        when(clock.instant()).thenReturn(SALE_TIME.plusSeconds(8 * 3600));
        query(admin, "/admin/orders/" + orderNo).andExpect(status().isUnauthorized());

        String forbidden = "qa" + suffix + "role";
        register(forbidden, Map.of("role", "ADMIN")).andExpect(status().isBadRequest());
        assertThat(jdbc.sql("SELECT COUNT(*) FROM accounts WHERE username = :name")
                .param("name", forbidden).query(Long.class).single()).isZero();
    }

    @Test
    void serializesIdenticalRequestsAndConflictingCrossSessionRequests() throws Exception {
        String first = fixture(6, 8000);
        String second = fixture(6, 8000);
        String token = visitor("cross");
        List<MvcResult> identical = inParallel(
                () -> order(token, first, "identical", "ADULT", 2).andReturn(),
                () -> order(token, first, "identical", "ADULT", 2).andReturn());
        assertThat(identical).extracting(result -> result.getResponse().getStatus()).containsExactlyInAnyOrder(200, 201);
        assertThat(read(identical.get(0)).path("orderNo").asText()).isEqualTo(read(identical.get(1)).path("orderNo").asText());
        assertBalance(first, 4, 2, 1);

        List<MvcResult> cross = inParallel(
                () -> order(token, first, "cross-session", "ADULT", 1).andReturn(),
                () -> order(token, second, "cross-session", "ADULT", 1).andReturn());
        assertThat(cross).extracting(result -> result.getResponse().getStatus()).containsExactlyInAnyOrder(201, 409);
        if (cross.get(0).getResponse().getStatus() == 201) {
            assertBalance(first, 3, 3, 2);
            assertBalance(second, 6, 0, 0);
        } else {
            assertBalance(first, 4, 2, 1);
            assertBalance(second, 5, 1, 1);
        }
    }

    @Test
    void lastTicketCanOnlyBeReservedOnceAcrossTicketTypes() throws Exception {
        String session = fixture(1, 8000);
        String left = visitor("left");
        String right = visitor("right");
        List<MvcResult> results = inParallel(
                () -> order(left, session, "same-key-different-tourist", "ADULT", 1).andReturn(),
                () -> order(right, session, "same-key-different-tourist", "STUDENT", 1).andReturn());
        assertThat(results).extracting(result -> result.getResponse().getStatus()).containsExactlyInAnyOrder(201, 409);
        MvcResult rejection = results.stream().filter(result -> result.getResponse().getStatus() == 409).findFirst().orElseThrow();
        assertThat(read(rejection).path("code").asText()).isEqualTo("QUOTA_INSUFFICIENT");
        assertBalance(session, 0, 1, 1);
    }

    @Test
    void rollsBackTheOrderIfQuotaHistoryCannotAcceptTheClockAndAllowsRetry() throws Exception {
        String session = fixture(6, 8000);
        String token = visitor("rollback");
        when(clock.instant()).thenReturn(OPENING.minusSeconds(1));
        order(token, session, "undo", "ADULT", 2).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("CLOCK_OUT_OF_SYNC"));
        assertBalance(session, 6, 0, 0);
        query(token, "/orders/by-request/undo").andExpect(status().isNotFound());
        when(clock.instant()).thenReturn(SALE_TIME);
        order(token, session, "undo", "ADULT", 2).andExpect(status().isCreated());
        assertBalance(session, 4, 2, 1);
    }

    @Test
    void rejectsTotalsAboveTheClientExactIntegerRangeWithoutReserving() throws Exception {
        String session = fixture(Integer.MAX_VALUE, Integer.MAX_VALUE);
        String token = visitor("large");
        order(token, session, "oversized-total", "ADULT", Integer.MAX_VALUE).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_INPUT"));
        assertBalance(session, Integer.MAX_VALUE, 0, 0);
    }

    @Test
    void accountHistoryUsesStablePrivatePages() throws Exception {
        String session = fixture(8,8000);
        String a = visitor("alpha");
        String b = login("/auth/login",users.get(0),VISITOR_PASSWORD);
        String c = visitor("beta");
        assertThat(b).isNotEqualTo(a);
        mvc.perform(get(API+"/orders")).andExpect(status().isUnauthorized());
        query(login("/admin/auth/login","m11_it_admin","Integration-only-Admin-42"),"/orders")
                .andExpect(status().isForbidden());
        var numbers = new ArrayList<String>();
        for (int i=0;i<3;i++) {
            numbers.add(read(order(a,session,"r"+i,"ADULT",2).andExpect(status().isCreated())
                    .andReturn()).get("orderNo").asText());
        }
        String first = numbers.get(0);
        String cursor = read(query(b,"/orders?limit=2").andExpect(status().isOk())
                .andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].orderNo").value(numbers.get(2)))
                .andExpect(jsonPath("$.items[1].orderNo").value(numbers.get(1)))
                .andExpect(jsonPath("$.items[0].totalPriceFen").value(16000))
                .andExpect(jsonPath("$.items[0].ticketCode").doesNotExist()).andReturn()).get("nextCursor").asText();
        order(a,session,"r3","ADULT",1).andExpect(status().isCreated());
        query(b,"/orders?cursor="+cursor).andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].orderNo").value(first))
                .andExpect(jsonPath("$.nextCursor").isEmpty());
        query(c,"/orders").andExpect(jsonPath("$.items").isEmpty());
        for (var path : List.of("/orders/"+first,"/orders/by-request/r0","/orders/"+first+"/refund",
                "/orders/"+first+"/issuance")) query(c,path).andExpect(status().isNotFound());
        query(c,"/orders?cursor="+cursor).andExpect(status().isBadRequest());
        for (var bad : List.of("cursor="+cursor+"x","statusGroup=PAID&cursor="+cursor,"limit=101",
                "accountId=1","statusGroup=OTHER","limit=0")) {
            query(a,"/orders?"+bad).andExpect(status().isBadRequest());
        }
        for (var group : List.of("ALL","PENDING_PAYMENT","PAID","CLOSED","REFUND_PROCESSING","REFUNDED")) {
            query(b,"/orders?statusGroup="+group).andExpect(status().isOk())
                    .andExpect(jsonPath("$.items.length()").value(
                            group.equals("ALL") || group.equals("PENDING_PAYMENT") ? 4 : 0));
        }
    }

    @Test
    void quotesArePairedAndCheckedAgainstTheOriginalSnapshotBeforeCurrentPrice() throws Exception {
        String session = fixture(6, 8000);
        String buyer = visitor("offer");
        var body = json.createObjectNode().put("requestId", "quote").put("sessionCode", session)
                .put("ticketTypeCode", "ADULT").put("quantity", 2).put("expectedUnitPriceFen", 8000);
        Callable<ResultActions> submit = () -> mvc.perform(post(API + "/orders").header("Authorization", buyer)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body)));
        submit.call().andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_INPUT"));
        body.put("expectedPolicyCode", "FULL_REFUND_BEFORE_START");
        jdbc.sql("UPDATE session_ticket_types SET unit_price_fen=9000 WHERE session_id=? AND code='ADULT'")
                .param(sessionId(session)).update();
        submit.call().andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("OFFER_CHANGED"))
                .andExpect(jsonPath("$.latestOffer.unitPriceFen").value(9000));
        body.put("expectedUnitPriceFen", 9000).put("requestId", "newprice");
        jdbc.sql("UPDATE session_ticket_types SET refund_policy_code='NO_REFUND', refund_rule='不可退' WHERE session_id=?")
                .param(sessionId(session)).update();
        submit.call().andExpect(status().isConflict()).andExpect(jsonPath("$.latestOffer.refundPolicyCode").value("NO_REFUND"));
        assertBalance(session, 6, 0, 0);
        body.put("expectedPolicyCode", "NO_REFUND").put("requestId", "final");
        submit.call().andExpect(status().isCreated()).andExpect(jsonPath("$.canPay").value(true));
        jdbc.sql("UPDATE session_ticket_types SET unit_price_fen=9500 WHERE session_id=?").param(sessionId(session)).update();
        query(buyer, "/orders/by-request/final").andExpect(status().isOk()).andExpect(jsonPath("$.totalPriceFen").value(18000));
        submit.call().andExpect(status().isOk()).andExpect(jsonPath("$.refundPolicy.code").value("NO_REFUND"));
        body.put("expectedUnitPriceFen", 9500);
        submit.call().andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("REQUEST_CONFLICT"));
        body.put("quantity", 5).put("requestId", "large");
        submit.call().andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("QUOTA_INSUFFICIENT"));
        jdbc.sql("UPDATE session_ticket_types SET refund_policy_code='LEGACY_UNSPECIFIED' WHERE session_id=?")
                .param(sessionId(session)).update();
        order(buyer, session, "unknown", "ADULT", 1).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("POLICY_UNCONFIRMED"));
        assertBalance(session, 4, 2, 1);
    }

    private String fixture(int capacity, int adultPrice) {
        String code = ("QA-ORDER-" + suffix + "-" + sessions.size()).toUpperCase(Locale.ROOT);
        LocalDateTime start = START.plusDays(sessions.size());
        sessions.add(code);
        when(clock.instant()).thenReturn(OPENING);
        quota.create(new SessionQuotaCommands.NewSession(code, attraction, start, start.plusHours(1),
                start.minusMinutes(5), capacity, "m11-test"));
        when(clock.instant()).thenReturn(SALE_TIME);
        jdbc.sql("""
                INSERT INTO session_ticket_types (session_id, code, name, unit_price_fen, refund_rule)
                VALUES (:id, 'ADULT', '普通票', :price, :refund), (:id, 'STUDENT', '学生票', 5000, :refund)
                """).param("id", sessionId(code)).param("price", adultPrice).param("refund", EXPECTED_REFUND).update();
        return code;
    }

    private Long sessionId(String session) {
        return jdbc.sql("SELECT id FROM visit_sessions WHERE code = :code").param("code", session).query(Long.class).single();
    }

    private void assertBalance(String session, int available, int reserved, int orders) {
        long id = sessionId(session);
        assertThat(jdbc.sql("SELECT available_count, reserved_count, sold_count FROM visit_sessions WHERE id = :id")
                .param("id", id).query((row, index) -> List.of(row.getInt(1), row.getInt(2), row.getInt(3))).single())
                .containsExactly(available, reserved, 0);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM ticket_orders WHERE session_id = :id")
                .param("id", id).query(Long.class).single()).isEqualTo(orders);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM session_quota_events WHERE session_id = :id AND event_kind = 'ORDER_RESERVED'")
                .param("id", id).query(Long.class).single()).isEqualTo(orders);
    }

    private String visitor(String role) throws Exception {
        String username = "qa" + suffix + role;
        users.add(username);
        register(username.toUpperCase(Locale.ROOT), Map.of()).andExpect(status().isCreated())
                .andExpect(jsonPath("$.role").value("TOURIST")).andExpect(jsonPath("$.username").value(username));
        return login("/auth/login", username, VISITOR_PASSWORD);
    }

    private ResultActions register(String username, Map<String, Object> extra) throws Exception {
        Map<String, Object> body = new java.util.HashMap<>(extra);
        body.put("username", username);
        body.put("password", VISITOR_PASSWORD);
        return mvc.perform(post(API + "/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(body)));
    }

    private String login(String endpoint, String user, String password) throws Exception {
        MvcResult result = mvc.perform(post(API + endpoint).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", user, "password", password))))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn();
        return "Bearer " + read(result).path("token").asText();
    }

    private ResultActions order(String token, String session, String request, String type, Object quantity) throws Exception {
        return mvc.perform(post(API + "/orders").header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("requestId", request, "sessionCode", session,
                        "ticketTypeCode", type, "quantity", quantity))));
    }

    private ResultActions query(String token, String endpoint) throws Exception {
        return mvc.perform(get(API + endpoint).header("Authorization", token));
    }

    private JsonNode read(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    private void delete(String sql, long id) {
        jdbc.sql(sql).param("id", id).update();
    }

    private static List<MvcResult> inParallel(Callable<MvcResult> first, Callable<MvcResult> second) throws Exception {
        var threads = Executors.newFixedThreadPool(2);
        var start = new CyclicBarrier(2);
        try {
            var left = threads.submit(() -> { start.await(10, TimeUnit.SECONDS); return first.call(); });
            var right = threads.submit(() -> { start.await(10, TimeUnit.SECONDS); return second.call(); });
            return List.of(left.get(15, TimeUnit.SECONDS), right.get(15, TimeUnit.SECONDS));
        } finally {
            threads.shutdownNow();
        }
    }
}
