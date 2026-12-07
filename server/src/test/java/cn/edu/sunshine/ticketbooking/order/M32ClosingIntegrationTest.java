package cn.edu.sunshine.ticketbooking.order;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:mysql://127.0.0.1:3306/ticket_booking_test",
        "ticketing.close.scan-enabled=false", "ticketing.refund.scan-enabled=false",
        "TICKET_ADMIN_USERNAME=m32_it_admin", "TICKET_ADMIN_PASSWORD=Integration-only-M32-Admin-42"
})
@AutoConfigureMockMvc
@ActiveProfiles("local")
@EnabledIfEnvironmentVariable(named = "TICKET_BOOKING_VERIFY_DB", matches = "true")
class M32ClosingIntegrationTest {
    private static final String ISO_DAY = "2026-12-20";
    private static final String DATE_AFTER = "2026-12-21";
    private static final Instant MIDNIGHT = Instant.parse("2026-12-20T16:00:00Z");
    private static final String TOURIST_PASSWORD = "Integration-only-M32-Visitor-42";
    private static final String RULE = "场次开始前且整单未核销时可退票";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcClient jdbc;
    @Autowired private PlatformTransactionManager manager;
    @MockitoBean private Clock clock;

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void pendingPaymentCrossingMidnightMustResolveBeforeClose(boolean commit) throws Exception {
        when(clock.instant()).thenReturn(MIDNIGHT.minusSeconds(600));
        String key = UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        String attraction = "M32-" + key;
        String session = "M32-S-" + key;
        String username = "v32" + key.toLowerCase();
        String admin = login("/admin/auth/login", "m32_it_admin", "Integration-only-M32-Admin-42");
        post("/admin/attractions", admin, Map.of("requestId", key + "-site", "code", attraction,
                "name", "收盘并发验收景点", "region", "测试区", "description", "独立验收",
                "openingHours", "08:00-18:00", "notice", "测试", "refundRule", RULE), 201);
        post("/admin/sessions", admin, Map.of("requestId", key + "-session", "sessionCode", session,
                "attractionCode", attraction, "startsAt", DATE_AFTER + "T10:00:00+08:00",
                "endsAt", DATE_AFTER + "T11:00:00+08:00", "salesCutoffAt", DATE_AFTER + "T09:55:00+08:00",
                "capacity", 6, "reason", "跨午夜验收"), 201);
        post("/admin/sessions/" + session + "/ticket-types", admin, Map.of("requestId", key + "-type",
                "code", "ADULT", "name", "普通票", "unitPriceFen", 8000, "refundRule", RULE), 201);
        post("/auth/register", null, Map.of("username", username, "password", TOURIST_PASSWORD), 201);
        String tourist = login("/auth/login", username, TOURIST_PASSWORD);

        when(clock.instant()).thenReturn(MIDNIGHT.minusSeconds(60));
        String order = order(tourist, session, key + "-order");
        Map<String, String> scope = Map.of("date", ISO_DAY, "attractionCode", attraction, "sessionCode", session);
        assertThat(post("/admin/reports/close", admin, scope, 409).path("code").asText()).isEqualTo("REPORT_DAY_OPEN");
        var written = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var executor = Executors.newSingleThreadExecutor();
        try {
            when(clock.instant()).thenReturn(MIDNIGHT.minusSeconds(1));
            var payment = executor.submit(() -> new TransactionTemplate(manager).execute(status -> {
                try {
                    post("/orders/" + order + "/mock-payment", tourist,
                            Map.of("requestId", key + "-pay", "amountFen", 8000), 200);
                    written.countDown();
                    assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
                    if (!commit) {
                        status.setRollbackOnly();
                    }
                    return true;
                } catch (Exception failure) {
                    throw new IllegalStateException(failure);
                }
            }));
            assertThat(written.await(10, TimeUnit.SECONDS)).as("付款已写入但未提交").isTrue();
            when(clock.instant()).thenReturn(MIDNIGHT.plusSeconds(1));
            JsonNode pending = post("/admin/reports/close", admin, scope, 409);
            assertThat(pending.path("code").asText()).isEqualTo("REPORT_WRITERS_PENDING");
            JsonNode provisional = query(admin, "AS_OF", ISO_DAY, attraction);
            assertThat(provisional.path("closeStatus").asText()).isEqualTo("PROVISIONAL");
            assertThat(provisional.path("summary").path("paidFen").asInt()).isZero();
            release.countDown();
            assertThat(payment.get(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
        }

        JsonNode closed = post("/admin/reports/close", admin, scope, 200);
        JsonNode recorded = closed.path("recorded");
        var totals = recorded.path("summary");
        assertThat(totals.path("paidFen").asInt()).isEqualTo(commit ? 8000 : 0);
        assertThat(totals.path("issued").asInt()).isEqualTo(commit ? 1 : 0);
        assertThat(totals.path("reserved").asInt()).isEqualTo(commit ? 0 : 1);
        assertThat(totals.path("sold").asInt()).isEqualTo(commit ? 1 : 0);
        assertThat(closed.path("details").get(0).path("status").asText()).isEqualTo(commit ? "PAID" : "PENDING_PAYMENT");
        var before = query(admin, "TRADE", ISO_DAY, attraction);
        assertThat(before.path("details").findValuesAsText("kind").contains("PAYMENT")).isEqualTo(commit);
        assertThat(query(admin, "TRADE", DATE_AFTER, attraction).path("summary").path("paidFen").asInt()).isZero();

        when(clock.instant()).thenReturn(MIDNIGHT);
        String legacy = order(tourist, session, key + "-midnight");
        assertThat(query(admin, "TRADE", ISO_DAY, attraction).path("summary").path("orderCount").asInt()).isEqualTo(1);
        assertThat(query(admin, "TRADE", DATE_AFTER, attraction).path("summary").path("orderCount").asInt()).isEqualTo(1);
        when(clock.instant()).thenReturn(MIDNIGHT.plusSeconds(2));
        JsonNode repeat = post("/admin/reports/close", admin, scope, 200);
        assertThat(repeat.path("recorded")).isEqualTo(recorded);
        assertThat(repeat.path("historyDrift").asBoolean()).isFalse();

        // Simulate a V13 order: keep its real order and allocation facts, omit the V14 creation transition.
        jdbc.sql("DELETE h FROM order_state_transitions h JOIN ticket_orders o ON o.id = h.order_id WHERE o.order_no = :no")
                .param("no", legacy).update();
        when(clock.instant()).thenReturn(MIDNIGHT.plusSeconds(86400 + 30));
        String renewedTourist = login("/auth/login", username, TOURIST_PASSWORD);
        admin = login("/admin/auth/login", "m32_it_admin", "Integration-only-M32-Admin-42");
        post("/orders/" + legacy + "/cancel", renewedTourist, Map.of("requestId", key + "-legacy-close"), 200);
        JsonNode old = query(admin, "AS_OF", DATE_AFTER, attraction).path("details").get(1);
        JsonNode current = query(admin, "AS_OF", "2026-12-22", attraction).path("details").get(1);
        assertThat(old.path("orderNo").asText()).isEqualTo(legacy);
        assertThat(old.path("status").asText()).isEqualTo("PENDING_PAYMENT");
        assertThat(old.path("historySource").asText()).isEqualTo("DERIVED");
        assertThat(current.path("status").asText()).isEqualTo("CLOSED");
        assertThat(current.path("historySource").asText()).isEqualTo("TRANSITION_LOG");
        String otherAttraction = jdbc.sql("SELECT code FROM attractions WHERE code <> :code ORDER BY id LIMIT 1")
                .param("code", attraction).query(String.class).single();
        assertThat(query(admin, "TRADE", ISO_DAY, otherAttraction).path("details").findValuesAsText("orderNo"))
                .doesNotContain(order);
        if (commit) {
            verifyReportsFlagInconsistentEvidence(admin, attraction, order, legacy);
        }
        System.out.println("M32 MIDNIGHT " + json.writeValueAsString(Map.of("transaction", commit ? "COMMIT" : "ROLLBACK",
                "blockedWhilePending", true, "orderNo", order, "legacyOrderNo", legacy, "summary", totals,
                "legacyBefore", old, "legacyAfter", current, "repeatedCloseUnchanged", true)));
    }

    private void verifyReportsFlagInconsistentEvidence(String admin, String attraction, String paid, String legacy) {
        new TransactionTemplate(manager).executeWithoutResult(transaction -> {
            try {
                // Inject inconsistencies in this transaction only. The acceptance fixture remains genuine.
                jdbc.sql("""
                        UPDATE order_state_transitions h JOIN ticket_orders o ON o.id = h.order_id
                        SET h.to_status = 'PAID' WHERE o.order_no = :no
                        """).param("no", legacy).update();
                var conflict = query(admin, "AS_OF", "2026-12-22", attraction).path("details").get(1);
                assertThat(conflict.path("historyConflict").asBoolean()).isTrue();
                assertThat(conflict.path("status").asText()).isEqualTo("PAID");
                assertThat(conflict.path("derivedStatus").asText()).isEqualTo("CLOSED");

                jdbc.sql("""
                        UPDATE mock_payments p JOIN ticket_orders o ON o.id = p.order_id
                        SET p.paid_at_utc = :end WHERE o.order_no = :no
                        """).param("no", paid).param("end", LocalDateTime.ofInstant(MIDNIGHT, ZoneOffset.UTC)).update();
                String session = conflict.path("sessionCode").asText();
                var drift = request(get("/api/v1/admin/reports").header("Authorization", admin).param("mode", "AS_OF")
                        .param("date", ISO_DAY).param("attractionCode", attraction).param("sessionCode", session), 200);
                assertThat(drift.path("recorded").path("summary").path("paidFen").asInt()).isEqualTo(8000);
                assertThat(drift.path("summary").path("paidFen").asInt()).isZero();
                assertThat(drift.path("historyDrift").asBoolean()).isTrue();
                System.out.println("M32 CONFLICT " + json.writeValueAsString(Map.of("order", conflict,
                        "recordedPaidFen", 8000, "recalculatedPaidFen", 0, "historyDrift", true)));
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            } finally {
                transaction.setRollbackOnly();
            }
        });
    }

    private String order(String tourist, String session, String request) throws Exception {
        return post("/orders", tourist, Map.of("requestId", request, "sessionCode", session,
                "ticketTypeCode", "ADULT", "quantity", 1), 201).path("orderNo").asText();
    }

    private String login(String route, String username, String password) throws Exception {
        return "Bearer " + post(route, null, Map.of("username", username, "password", password), 200).path("token").asText();
    }

    private JsonNode query(String token, String mode, String date, String attraction) throws Exception {
        return request(get("/api/v1/admin/reports").header("Authorization", token)
                .param("mode", mode).param("date", date).param("attractionCode", attraction), 200);
    }

    private JsonNode post(String path, String token, Map<String, ?> body, int expected) throws Exception {
        var request = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/v1" + path)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
        if (token != null) {
            request.header("Authorization", token);
        }
        return request(request, expected);
    }

    private JsonNode request(RequestBuilder request, int expected) throws Exception {
        var response = mvc.perform(request).andReturn().getResponse();
        var body = json.readTree(response.getContentAsByteArray());
        assertThat(response.getStatus()).as("HTTP 响应 %s", body).isEqualTo(expected);
        return body;
    }
}
