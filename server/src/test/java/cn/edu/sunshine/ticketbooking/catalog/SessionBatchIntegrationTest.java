package cn.edu.sunshine.ticketbooking.catalog;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * M5.4 批量排期正式集成测试（T09）。
 *
 * 只通过公开 HTTP 接口与数据库复核，不引用业务实现类。运行前置：
 * TICKET_BOOKING_VERIFY_DB=true，且只能指向隔离库 ticket_booking_test。
 * 代码里锁定的原因码、状态名、日志动作名和错误码，见
 * 草稿/M5.4/批量排期验收/契约假设.md。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:mysql://127.0.0.1:${TICKET_M54_DB_PORT:3306}/ticket_booking_test",
        "ticketing.close.scan-enabled=false",
        "ticketing.refund.scan-enabled=false",
        "TICKET_ADMIN_USERNAME=m54_it_admin",
        "TICKET_ADMIN_PASSWORD=Integration-only-M54-Admin-42"
})
@AutoConfigureMockMvc
@ActiveProfiles("local")
@EnabledIfEnvironmentVariable(named = "TICKET_BOOKING_VERIFY_DB", matches = "true")
class SessionBatchIntegrationTest {
    private static final String API = "/api/v1";
    private static final String BATCHES = API + "/admin/session-batches";
    private static final String PREVIEW = BATCHES + "/preview";
    private static final String ADMIN_USER = "m54_it_admin";
    private static final String ADMIN_PASSWORD = "Integration-only-M54-Admin-42";
    private static final String VISITOR_PASSWORD = "Integration-only-M54-Visitor-42";
    private static final String CHECKER_PASSWORD = "Integration-only-M54-Checker-42";
    private static final Instant NOW = Instant.parse("2032-02-20T00:00:00Z");
    private static final DateTimeFormatter SQL_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    // 与 SessionBatchController / V20 实现一致的逐项原因码
    private static final String SESSION_EXISTS = "EXISTING";
    private static final String SLOT_OVERLAP = "OVERLAP";
    private static final String DUPLICATE_IN_BATCH = "BATCH_DUPLICATE";
    private static final String BATCH_OVERLAP = "BATCH_OVERLAP";
    private static final String SALES_PAUSED = "SALES_PAUSED";
    private static final String TEMPORARY_CLOSURE = "TEMPORARY_CLOSURE";
    private static final String SALES_CUTOFF_PASSED = "SALES_CLOSED";
    private static final String INVALID_TIME = "INVALID_TIME";
    private static final String NO_TICKET_TYPE = "NO_TICKET_TYPE";
    private static final String UNSELECTED = "DESELECTED";
    private static final String WRITE_FAILED = "WRITE_FAILED";

    // 操作日志契约：主日志 B-批次号，逐项子日志 B-批次号-项目序号，场次日志再加 -S
    private static final String MASTER_ACTION = "SESSION_BATCH_CREATED";
    private static final String ITEM_ACTION = "SESSION_BATCH_ITEM";
    private static final String CREATED_ACTION = "SESSION_CREATED";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcClient jdbc;
    @MockitoBean private Clock clock;

    private String suffix;
    private String prefix;
    private String adminToken;
    private final Set<String> attractionCodes = new LinkedHashSet<>();
    private final Set<String> batchIds = new LinkedHashSet<>();
    private final Set<String> accountNames = new LinkedHashSet<>();
    private final List<String> triggers = new ArrayList<>();

    @BeforeEach
    void prepare() throws Exception {
        // 防止误连演示库或开发库：本类会写入并清理夹具。
        assertThat(jdbc.sql("SELECT DATABASE()").query(String.class).single())
                .as("M5.4 集成测试只能运行在隔离库").isEqualTo("ticket_booking_test");
        suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase(Locale.ROOT);
        prefix = "m54" + suffix.toLowerCase(Locale.ROOT) + "-";
        when(clock.instant()).thenReturn(NOW);
        adminToken = login("/admin/auth/login", ADMIN_USER, ADMIN_PASSWORD);
    }

    @AfterEach
    void cleanUp() {
        if (suffix == null) {
            return;
        }
        dropTriggers();
        List<Long> attractionIds = new ArrayList<>();
        for (String code : attractionCodes) {
            jdbc.sql("SELECT id FROM attractions WHERE code = :code").param("code", code)
                    .query(Long.class).optional().ifPresent(attractionIds::add);
        }
        List<Long> sessionIds = attractionIds.isEmpty() ? List.of()
                : jdbc.sql("SELECT id FROM visit_sessions WHERE attraction_id IN (:ids)")
                .param("ids", attractionIds).query(Long.class).list();
        List<String> sessionCodes = sessionIds.isEmpty() ? List.of()
                : jdbc.sql("SELECT code FROM visit_sessions WHERE id IN (:ids)")
                .param("ids", sessionIds).query(String.class).list();

        // 只按 V20 的两张已知表和本次样本的 attraction_id 删批次夹具：
        // 先删 session_batch_items（join session_batches 后按归属景点），再删 session_batches。
        for (Long attractionId : attractionIds) {
            deleteOwnBatchRows(attractionId);
        }

        if (!attractionIds.isEmpty()) {
            jdbc.sql("DELETE FROM operation_logs WHERE attraction_id IN (:ids)")
                    .param("ids", attractionIds).update();
        }
        jdbc.sql("DELETE FROM operation_logs WHERE request_id LIKE :pattern")
                .param("pattern", prefix + "%").update();
        for (String batchId : batchIds) {
            jdbc.sql("DELETE FROM operation_logs WHERE entity_ref = :ref")
                    .param("ref", batchId).update();
        }
        if (!sessionCodes.isEmpty()) {
            jdbc.sql("DELETE FROM operation_logs WHERE entity_ref IN (:codes)")
                    .param("codes", sessionCodes).update();
        }

        if (!attractionIds.isEmpty()) {
            jdbc.sql("""
                    DELETE e FROM session_quota_events e
                    JOIN visit_sessions s ON s.id = e.session_id WHERE s.attraction_id IN (:ids)
                    """).param("ids", attractionIds).update();
            jdbc.sql("""
                    DELETE t FROM session_ticket_types t
                    JOIN visit_sessions s ON s.id = t.session_id WHERE s.attraction_id IN (:ids)
                    """).param("ids", attractionIds).update();
            jdbc.sql("DELETE FROM visit_sessions WHERE attraction_id IN (:ids)")
                    .param("ids", attractionIds).update();
            jdbc.sql("""
                    DELETE ce FROM closure_events ce
                    JOIN attraction_closures c ON c.id = ce.closure_id WHERE c.attraction_id IN (:ids)
                    """).param("ids", attractionIds).update();
            jdbc.sql("DELETE FROM attraction_closures WHERE attraction_id IN (:ids)")
                    .param("ids", attractionIds).update();
        }
        for (String name : accountNames) {
            jdbc.sql("""
                    DELETE g FROM attraction_checker_grants g
                    JOIN accounts a ON a.id = g.account_id WHERE a.username = :name
                    """).param("name", name).update();
            jdbc.sql("""
                    DELETE s FROM account_sessions s
                    JOIN accounts a ON a.id = s.account_id WHERE a.username = :name
                    """).param("name", name).update();
            jdbc.sql("DELETE FROM accounts WHERE username = :name").param("name", name).update();
        }
        if (!attractionIds.isEmpty()) {
            jdbc.sql("DELETE FROM attraction_checker_grants WHERE attraction_id IN (:ids)")
                    .param("ids", attractionIds).update();
            jdbc.sql("DELETE FROM attraction_controls WHERE attraction_id IN (:ids)")
                    .param("ids", attractionIds).update();
            jdbc.sql("DELETE FROM attractions WHERE id IN (:ids)")
                    .param("ids", attractionIds).update();
        }
        dropTriggers();
    }

    // ------------------------------------------------------------------ 预览只读、规范化与边界

    @Test
    void previewNormalizesInputAndWritesNothing() throws Exception {
        String site = attraction("A");
        List<Map<String, Object>> slots = standardSlots();
        Map<String, Object> raw = input(site, "2032-03-01", "2032-03-07",
                List.of(7, 1, 2, 3, 4, 5, 6),
                List.of("2032-03-05", "2032-03-02", "2032-03-05"), slots);
        Counts before = counts(site);

        Reply reply = preview(adminToken, raw);
        assertThat(reply.status()).as("%s", reply.body()).isEqualTo(200);
        JsonNode view = reply.body();

        assertThat(view.path("batchId").isMissingNode() || view.path("batchId").isNull())
                .as("预览没有批次号").isTrue();
        assertThat(view.path("digest").asText()).matches("[0-9a-f]{64}");
        assertThat(view.path("total").asInt()).isEqualTo(10);
        assertThat(view.path("created").asInt()).isZero();
        assertThat(view.path("skipped").asInt()).isZero();
        assertThat(view.path("failed").asInt()).isZero();
        assertThat(view.path("input").path("weekdays")).isEqualTo(json.valueToTree(List.of(1, 2, 3, 4, 5, 6, 7)));
        assertThat(strings(view.path("input").path("excludedDates")))
                .containsExactly("2032-03-02", "2032-03-05");

        List<JsonNode> items = items(view);
        assertThat(items).hasSize(10);
        List<String> dates = new ArrayList<>();
        List<Integer> ids = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            JsonNode item = items.get(i);
            ids.add(item.path("id").asInt());
            dates.add(item.path("date").asText());
            assertItem(item, "READY", null);
            assertThat(item.path("start").asText())
                    .isEqualTo(i % 2 == 0 ? "09:00" : "13:00");
            assertThat(item.path("end").asText())
                    .isEqualTo(i % 2 == 0 ? "11:00" : "15:00");
        }
        assertThat(ids).containsExactly(1, 2, 3, 4, 5, 6, 7, 8, 9, 10);
        assertThat(dates).containsExactly(
                "2032-03-01", "2032-03-01", "2032-03-03", "2032-03-03", "2032-03-04",
                "2032-03-04", "2032-03-06", "2032-03-06", "2032-03-07", "2032-03-07");
        assertThat(counts(site)).as("预览不得落库").isEqualTo(before);

        JsonNode normalized = previewOk(input(site, "2032-03-01", "2032-03-07",
                List.of(1, 2, 3, 4, 5, 6, 7), List.of("2032-03-02", "2032-03-05"), slots));
        assertThat(normalized.path("digest").asText()).isEqualTo(view.path("digest").asText());
        assertThat(normalized.path("input")).isEqualTo(view.path("input"));
        assertThat(counts(site)).isEqualTo(before);
    }

    @Test
    void previewEnforcesRangeAndExpandedTargetLimits() throws Exception {
        String site = attraction("A");
        List<Integer> everyDay = List.of(1, 2, 3, 4, 5, 6, 7);
        Map<String, Object> oneSlot = slot("09:00", "11:00", 30, 10, adult());

        assertThat(previewOk(input(site, "2032-03-01", "2032-03-31", List.of(1), List.of(),
                List.of(oneSlot))).path("total").asInt()).isEqualTo(5);

        assertInvalid(preview(adminToken, input(site, "2032-03-01", "2032-04-01", List.of(1),
                List.of(), List.of(oneSlot))), 400, "INVALID_INPUT");

        List<Map<String, Object>> four = List.of(
                slot("08:00", "09:00", 15, 5, adult()),
                slot("09:00", "10:00", 15, 5, adult()),
                slot("13:00", "14:00", 15, 5, adult()),
                slot("14:00", "15:00", 15, 5, adult()));
        JsonNode hundred = previewOk(input(site, "2032-03-01", "2032-03-25", everyDay, List.of(), four));
        assertThat(hundred.path("total").asInt()).isEqualTo(100);
        assertThat(statuses(hundred)).hasSize(100).containsOnly("READY");

        assertInvalid(preview(adminToken, input(site, "2032-03-01", "2032-03-26", everyDay,
                List.of(), four)), 400, "INVALID_INPUT");

        // 排除日期先于数量校验：104 个展开目标排除一天后正好 100。
        JsonNode excluded = previewOk(input(site, "2032-03-01", "2032-03-26", everyDay,
                List.of("2032-03-10"), four));
        assertThat(excluded.path("total").asInt()).isEqualTo(100);

        // 32 个自然日即使只有 5 个展开目标也超范围。
        assertInvalid(preview(adminToken, input(site, "2032-03-01", "2032-04-01", List.of(1),
                List.of(), List.of(oneSlot))), 400, "INVALID_INPUT");
        assertInvalid(preview(adminToken, input(site, "2032-03-07", "2032-03-01", everyDay,
                List.of(), List.of(oneSlot))), 400, "INVALID_INPUT");
        assertInvalid(preview(adminToken, input(site, "2032-3-1", "2032-03-07", everyDay,
                List.of(), List.of(oneSlot))), 400, "INVALID_INPUT");
        assertInvalid(preview(adminToken, input(site, "2032-03-01", "2032-03-07", everyDay,
                List.of(), List.of())), 400, "INVALID_INPUT");
    }

    @Test
    void previewReportsExistingDuplicatesOverlapsAndRestrictions() throws Exception {
        String site = attraction("A");
        seedSession(site, "OLD-A", "2032-03-02T09:00:00", 120, 10, 0, 0, List.of(adult()));
        seedSession(site, "OLD-B", "2032-03-02T14:00:00", 60, 5, 0, 0, List.of(adult()));
        JsonNode sameDay = previewOk(input(site, "2032-03-02", "2032-03-02", List.of(2), List.of(),
                List.of(
                        slot("09:00", "11:00", 30, 10, adult()),
                        slot("11:00", "13:00", 30, 10, adult()),
                        slot("13:00", "15:00", 30, 10, adult()),
                        slot("13:00", "15:00", 30, 10, adult()))));
        assertThat(sameDay.path("total").asInt()).isEqualTo(4);
        assertThat(sameDay.path("skipped").asInt()).isEqualTo(3);
        List<JsonNode> sameItems = items(sameDay);
        assertItem(sameItems.get(0), "SKIPPED", SESSION_EXISTS);
        assertItem(sameItems.get(1), "READY", null); // 与旧场及前一项端点相邻
        assertItem(sameItems.get(2), "SKIPPED", SLOT_OVERLAP); // 与 14:00-15:00 部分相交
        // 批内重复/交叠在展开阶段按填写顺序判定（此时只排除已判无效或批内冲突的项），
        // 早于“与旧场相交”的复查；第 4 项与第 3 项同起止，因此是批内重复。
        assertItem(sameItems.get(3), "SKIPPED", DUPLICATE_IN_BATCH);

        String siteB = attraction("B");
        JsonNode duplicates = previewOk(input(siteB, "2032-03-03", "2032-03-03", List.of(3),
                List.of(), List.of(
                        slot("09:00", "11:00", 30, 10, adult()),
                        slot("09:00", "11:00", 30, 10, adult()),
                        slot("13:00", "15:00", 30, 10, adult()))));
        assertThat(duplicates.path("total").asInt()).isEqualTo(3);
        assertThat(duplicates.path("skipped").asInt()).isEqualTo(1);
        assertItem(items(duplicates).get(0), "READY", null);
        assertItem(items(duplicates).get(1), "SKIPPED", DUPLICATE_IN_BATCH);
        assertItem(items(duplicates).get(2), "READY", null);

        String siteC = attraction("C");
        JsonNode inBatchOverlap = previewOk(input(siteC, "2032-03-03", "2032-03-03", List.of(3),
                List.of(), List.of(
                        slot("09:00", "11:00", 30, 10, adult()),
                        slot("10:30", "12:30", 30, 10, adult()))));
        assertItem(items(inBatchOverlap).get(0), "READY", null);
        assertItem(items(inBatchOverlap).get(1), "SKIPPED", BATCH_OVERLAP);

        String siteD = attraction("D");
        closure(siteD, "TEMPORARY_CLOSURE", "2032-03-04T08:00:00", "2032-03-04T09:00:00", 1);
        closure(siteD, "TEMPORARY_CLOSURE", "2032-03-04T09:30:00", "2032-03-04T10:00:00", 2);
        closure(siteD, "SALES_PAUSE", "2032-03-04T14:00:00", "2032-03-04T15:00:00", 3);
        List<Map<String, Object>> restrictedSlots = List.of(
                slot("09:00", "11:00", 30, 10, adult()),
                slot("13:00", "15:00", 30, 10, adult()),
                slot("17:00", "18:00", 30, 10, adult()));
        Map<String, Object> restrictedInput = input(siteD, "2032-03-04", "2032-03-04", List.of(4),
                List.of(), restrictedSlots);
        JsonNode restricted = previewOk(restrictedInput);
        assertItem(items(restricted).get(0), "SKIPPED", TEMPORARY_CLOSURE);
        assertItem(items(restricted).get(1), "SKIPPED", SALES_PAUSED);
        assertItem(items(restricted).get(2), "READY", null);

        // 解除后同一输入可重新通过；已解除限制不参与判定。
        jdbc.sql("""
                UPDATE attraction_closures SET reopened_at_utc = :now
                WHERE attraction_id = (SELECT id FROM attractions WHERE code = :code) AND version = 2
                """).param("now", LocalDateTime.ofInstant(NOW, ZoneOffset.UTC))
                .param("code", siteD).update();
        assertItem(items(previewOk(restrictedInput)).get(0), "READY", null);

        closure(siteD, "SALES_PAUSE", "2032-03-05T08:00:00", "2032-03-05T09:00:00", 4);
        JsonNode adjacentToClosure = previewOk(input(siteD, "2032-03-05", "2032-03-05", List.of(5),
                List.of(), List.of(slot("09:00", "11:00", 30, 10, adult()))));
        assertItem(items(adjacentToClosure).get(0), "READY", null);
    }

    @Test
    void previewReportsInvalidTimesPastCutoffAndMissingTicketTypes() throws Exception {
        String site = attraction("A");
        JsonNode problems = previewOk(input(site, "2032-03-02", "2032-03-02", List.of(2), List.of(),
                List.of(
                        slot("11:00", "11:00", 30, 10, adult()),
                        slot("12:00", "11:00", 30, 10, adult()),
                        slot("13:00", "15:00", 30, 10),
                        slot("15:00", "17:00", -1, 10, adult()))));
        assertItem(items(problems).get(0), "SKIPPED", INVALID_TIME);
        assertItem(items(problems).get(1), "SKIPPED", INVALID_TIME);
        assertItem(items(problems).get(2), "SKIPPED", NO_TICKET_TYPE);
        // 负提前停售分钟数属于单个时段的时间参数问题，按项跳过而不是整批 400。
        assertItem(items(problems).get(3), "SKIPPED", INVALID_TIME);

        String siteB = attraction("B");
        Map<String, Object> cutoffInput = input(siteB, "2032-03-02", "2032-03-02", List.of(2),
                List.of(), List.of(slot("09:00", "11:00", 30, 10, adult())));
        when(clock.instant()).thenReturn(Instant.parse("2032-03-02T00:29:59.999999Z"));
        // 时钟前移超过会话有效期，重新登录后再验证停售边界。
        adminToken = login("/admin/auth/login", ADMIN_USER, ADMIN_PASSWORD);
        assertItem(items(previewOk(cutoffInput)).get(0), "READY", null);
        when(clock.instant()).thenReturn(Instant.parse("2032-03-02T00:30:00Z"));
        assertItem(items(previewOk(cutoffInput)).get(0), "SKIPPED", SALES_CUTOFF_PASSED);
    }

    // ------------------------------------------------------------------ T09：14 目标、11 建、3 跳

    @Test
    void createsElevenSessionsAndSkipsThreeOfFourteenTargets() throws Exception {
        String site = attraction("A");
        String existing = seedSession(site, "OLD", "2032-03-01T09:00:00", 120, 10, 1, 1,
                List.of(adult(), student()));
        closure(site, "TEMPORARY_CLOSURE", "2032-03-04T13:00:00", "2032-03-04T15:00:00", 1);
        closure(site, "TEMPORARY_CLOSURE", "2032-03-06T09:00:00", "2032-03-06T11:00:00", 2);
        Map<String, Object> input = input(site, "2032-03-01", "2032-03-07",
                List.of(1, 2, 3, 4, 5, 6, 7), List.of(), standardSlots());

        JsonNode preview = previewOk(input);
        assertThat(preview.path("total").asInt()).isEqualTo(14);
        assertThat(preview.path("created").asInt()).isZero();
        assertThat(preview.path("skipped").asInt()).isEqualTo(3);
        assertThat(preview.path("failed").asInt()).isZero();
        List<JsonNode> previewItems = items(preview);
        assertItem(previewItems.get(0), "SKIPPED", SESSION_EXISTS);
        assertItem(previewItems.get(7), "SKIPPED", TEMPORARY_CLOSURE);
        assertItem(previewItems.get(10), "SKIPPED", TEMPORARY_CLOSURE);
        List<Integer> selected = new ArrayList<>();
        for (JsonNode item : previewItems) {
            if ("READY".equals(item.path("status").asText())) {
                selected.add(item.path("id").asInt());
            }
        }
        assertThat(selected).hasSize(11);

        SessionRow oldBefore = session(existing);
        List<TicketRow> oldTicketsBefore = tickets(existing);
        List<QuotaEventRow> oldEventsBefore = quotaEvents(existing);
        long oldLogsBefore = logsForSession(existing);
        Counts before = counts(site);

        // 请求号取满 64 字符，检查派生的每项子日志标识仍不超过 64。
        String requestId = pad(prefix + "batch", 64);
        Reply submitted = submit(adminToken, preview.path("input"), preview.path("digest").asText(),
                selected, requestId);
        assertThat(submitted.status()).as("%s", submitted.body()).isIn(200, 201);
        JsonNode view = submitted.body();
        String batchId = view.path("batchId").asText();
        assertThat(batchId).isNotBlank();
        batchIds.add(batchId);
        assertThat(view.path("digest").asText()).isEqualTo(preview.path("digest").asText());
        assertThat(view.path("input")).isEqualTo(preview.path("input"));
        assertThat(view.path("total").asInt()).isEqualTo(14);
        assertThat(view.path("created").asInt()).isEqualTo(11);
        assertThat(view.path("skipped").asInt()).isEqualTo(3);
        assertThat(view.path("failed").asInt()).isZero();
        assertThat(view.path("pending").asInt()).isZero();

        List<String> createdCodes = new ArrayList<>();
        List<JsonNode> submittedItems = items(view);
        for (int i = 0; i < submittedItems.size(); i++) {
            JsonNode item = submittedItems.get(i);
            assertThat(item.path("id").asInt()).isEqualTo(i + 1);
            if (i == 0 || i == 7 || i == 10) {
                assertItem(item, "SKIPPED", i == 0 ? SESSION_EXISTS : TEMPORARY_CLOSURE);
                continue;
            }
            assertItem(item, "CREATED", null);
            String code = item.path("sessionCode").asText();
            assertThat(code).matches("[A-Z0-9][A-Z0-9-]{0,31}");
            assertThat(createdCodes).doesNotContain(code);
            createdCodes.add(code);

            LocalDate date = LocalDate.parse(item.path("date").asText());
            LocalDateTime start = LocalDateTime.of(date, LocalTime.parse(item.path("start").asText()));
            LocalDateTime end = LocalDateTime.of(date, LocalTime.parse(item.path("end").asText()));
            SessionRow row = session(code);
            assertThat(row.startsAt()).isEqualTo(start);
            assertThat(row.endsAt()).isEqualTo(end);
            assertThat(row.salesCutoffAt()).isEqualTo(start.minusMinutes(30));
            assertThat(row.capacity()).isEqualTo(10);
            assertThat(row.reserved()).isZero();
            assertThat(row.sold()).isZero();
            assertThat(row.available()).isEqualTo(10);
            assertThat(tickets(code))
                    .extracting(TicketRow::code, TicketRow::name, TicketRow::unitPriceFen,
                            TicketRow::refundPolicyCode)
                    .containsExactlyInAnyOrder(
                            tuple("ADULT", "普通票", 8000, "FULL_REFUND_BEFORE_START"),
                            tuple("STUDENT", "学生票", 4000, "NO_REFUND"));
            assertThat(quotaEvents(code)).containsExactly(new QuotaEventRow("CREATED", 10, 0, 0));
        }
        assertThat(createdCodes).hasSize(11);
        assertThat(counts(site).sessions()).isEqualTo(before.sessions() + 11);
        assertThat(counts(site).ticketTypes()).isEqualTo(before.ticketTypes() + 22);
        assertThat(counts(site).quotaEvents()).isEqualTo(before.quotaEvents() + 11);
        assertThat(session(existing)).as("旧场不变").isEqualTo(oldBefore);
        assertThat(tickets(existing)).as("旧票种不变").isEqualTo(oldTicketsBefore);
        assertThat(quotaEvents(existing)).as("旧流水不变").isEqualTo(oldEventsBefore);
        assertThat(logsForSession(existing)).isEqualTo(oldLogsBefore);
        assertThat(sessionsAt(site, "2032-03-04T13:00:00")).isZero();
        assertThat(sessionsAt(site, "2032-03-06T09:00:00")).isZero();

        assertMasterLog(site, batchId);
        List<String> itemLogIds = itemLogRequestIds(batchId);
        assertThat(itemLogIds).as("14 个目标各一条子日志").hasSize(14).doesNotHaveDuplicates();
        for (String derived : itemLogIds) {
            assertThat(derived).matches("[A-Za-z0-9_-]{1,64}").startsWith("B-" + batchId + "-");
        }
        List<String> sessionLogIds = new ArrayList<>();
        for (String code : createdCodes) {
            String derived = createdLogRequestId(code);
            assertThat(derived).matches("[A-Za-z0-9_-]{1,64}").startsWith("B-" + batchId + "-")
                    .isNotEqualTo(requestId);
            sessionLogIds.add(derived);
            assertThat(ticketLogCount(code)).as("每个新场票种日志").isEqualTo(2);
        }
        assertThat(sessionLogIds).doesNotHaveDuplicates().hasSize(11);

        Reply got = call(get(BATCHES + "/" + batchId).header("Authorization", adminToken));
        assertThat(got.status()).as("%s", got.body()).isEqualTo(200);
        assertNoStore(got);
        assertSameBatchView(view, got.body());

        // 只知道原请求号时也能找回同一批次进度。
        Reply byRequest = call(get(BATCHES + "/by-request/" + requestId).header("Authorization", adminToken));
        assertThat(byRequest.status()).as("%s", byRequest.body()).isEqualTo(200);
        assertNoStore(byRequest);
        assertSameBatchView(view, byRequest.body());

        // 同请求同内容重放：返回原批次，不新增场次、票种、期初流水和日志。
        Counts afterSubmit = counts(site);
        Reply replayed = submit(adminToken, preview.path("input"), preview.path("digest").asText(),
                selected, requestId);
        assertThat(replayed.status()).as("%s", replayed.body()).isEqualTo(200);
        assertSameBatchView(view, replayed.body());
        assertThat(counts(site)).as("重放不得新增任何流水").isEqualTo(afterSubmit);

        // 游客日历：首日、中间日、末日与落库一致。
        assertCalendarDay(site, 1, 2, 18);
        assertCalendarDay(site, 4, 1, 10);
        assertCalendarDay(site, 7, 2, 20);
    }

    // ------------------------------------------------------------------ 事务中途失败与同请求恢复

    @Test
    void rollsBackMidTransactionFailuresAndResumesOnlyFailedItems() throws Exception {
        String site = attraction("A");
        long attractionId = attractionId(site);
        // 两个触发器分别落在不同目标的不同写入阶段，覆盖“场次/票种/期初流水”整项回滚。
        String quotaTrigger = triggerName("quota");
        String ticketTrigger = triggerName("ticket");
        createTrigger(quotaTrigger, "session_quota_events",
                quotaTriggerBody(attractionId, LocalDateTime.parse("2032-03-02T09:00:00")));
        createTrigger(ticketTrigger, "session_ticket_types",
                ticketTriggerBody(attractionId, LocalDateTime.parse("2032-03-03T13:00:00")));

        Map<String, Object> input = input(site, "2032-03-02", "2032-03-03",
                List.of(2, 3), List.of(), standardSlots());
        JsonNode preview = previewOk(input);
        assertThat(preview.path("total").asInt()).isEqualTo(4);
        assertThat(statuses(preview)).containsOnly("READY");

        String requestId = prefix + "failure";
        List<Integer> selected = List.of(1, 2, 3, 4);
        Reply failed = submit(adminToken, preview.path("input"), preview.path("digest").asText(),
                selected, requestId);
        assertThat(failed.status()).as("%s", failed.body()).isIn(200, 201);
        JsonNode failedView = failed.body();
        String batchId = failedView.path("batchId").asText();
        batchIds.add(batchId);
        assertThat(failedView.path("total").asInt()).isEqualTo(4);
        assertThat(failedView.path("created").asInt()).isEqualTo(2);
        assertThat(failedView.path("failed").asInt()).isEqualTo(2);
        assertThat(failedView.path("skipped").asInt()).isZero();
        assertThat(failedView.path("pending").asInt()).isZero();

        List<JsonNode> failedItems = items(failedView);
        assertItem(failedItems.get(0), "FAILED", WRITE_FAILED);
        assertItem(failedItems.get(1), "CREATED", null);
        assertItem(failedItems.get(2), "CREATED", null);
        assertItem(failedItems.get(3), "FAILED", WRITE_FAILED);
        for (int i : new int[]{0, 3}) {
            JsonNode item = failedItems.get(i);
            assertThat(item.path("sessionCode").isMissingNode() || item.path("sessionCode").isNull()
                    || item.path("sessionCode").asText().isEmpty()).as("失败项不得留下场次号").isTrue();
        }
        assertThat(counts(site).sessions()).as("失败项整项回滚").isEqualTo(2);
        assertThat(counts(site).ticketTypes()).as("失败项不留票种").isEqualTo(4);
        assertThat(counts(site).quotaEvents()).as("失败项不留期初流水").isEqualTo(2);
        assertThat(sessionsAt(site, "2032-03-02T09:00:00")).isZero();
        assertThat(sessionsAt(site, "2032-03-03T13:00:00")).isZero();

        String firstCode = failedItems.get(1).path("sessionCode").asText();
        String secondCode = failedItems.get(2).path("sessionCode").asText();
        assertThat(tickets(firstCode)).hasSize(2);
        assertThat(quotaEvents(firstCode)).containsExactly(new QuotaEventRow("CREATED", 10, 0, 0));
        assertThat(tickets(secondCode)).hasSize(2);
        assertThat(quotaEvents(secondCode)).containsExactly(new QuotaEventRow("CREATED", 10, 0, 0));

        assertMasterLog(site, batchId);
        // 失败项整项回滚，不能留下自己的目标日志；此时只有 2 个成功项的子日志。
        assertThat(itemLogRequestIds(batchId)).as("失败项不写目标子日志").hasSize(2);
        // 主日志 1 + 目标子日志 2 + 场次 2 + 票种 4 = 9。
        assertThat(counts(site).logs()).as("失败回滚后的日志数量").isEqualTo(9);
        String firstLog = createdLogRequestId(firstCode);
        String secondLog = createdLogRequestId(secondCode);
        assertThat(firstLog).isNotEqualTo(secondLog);

        Reply got = call(get(BATCHES + "/" + batchId).header("Authorization", adminToken));
        assertThat(got.status()).isEqualTo(200);
        assertNoStore(got);
        assertSameBatchView(failedView, got.body());
        Reply failedProgress = call(get(BATCHES + "/by-request/" + requestId)
                .header("Authorization", adminToken));
        assertThat(failedProgress.status()).as("%s", failedProgress.body()).isEqualTo(200);
        assertNoStore(failedProgress);
        assertSameBatchView(failedView, failedProgress.body());

        // 去掉注入后同请求恢复：成功项和跳过项保持原结果，只补做失败项。
        dropTrigger(quotaTrigger);
        dropTrigger(ticketTrigger);
        Reply resumed = submit(adminToken, preview.path("input"), preview.path("digest").asText(),
                selected, requestId);
        assertThat(resumed.status()).as("%s", resumed.body()).isEqualTo(200);
        JsonNode resumedView = resumed.body();
        assertThat(resumedView.path("batchId").asText()).isEqualTo(batchId);
        assertThat(resumedView.path("total").asInt()).isEqualTo(4);
        assertThat(resumedView.path("created").asInt()).isEqualTo(4);
        assertThat(resumedView.path("failed").asInt()).isZero();
        assertThat(resumedView.path("skipped").asInt()).isZero();
        assertThat(resumedView.path("pending").asInt()).isZero();
        List<JsonNode> resumedItems = items(resumedView);
        assertThat(statuses(resumedView)).containsOnly("CREATED");
        assertThat(resumedItems.get(1).path("sessionCode").asText()).isEqualTo(firstCode);
        assertThat(resumedItems.get(2).path("sessionCode").asText()).isEqualTo(secondCode);
        assertThat(createdLogRequestId(firstCode)).isEqualTo(firstLog);
        assertThat(createdLogRequestId(secondCode)).isEqualTo(secondLog);
        assertThat(itemLogRequestIds(batchId)).as("恢复后每个目标一条子日志").hasSize(4);

        assertThat(counts(site).sessions()).isEqualTo(4);
        assertThat(counts(site).ticketTypes()).isEqualTo(8);
        assertThat(counts(site).quotaEvents()).isEqualTo(4);
        List<String> resumedLogIds = new ArrayList<>();
        for (JsonNode item : resumedItems) {
            String code = item.path("sessionCode").asText();
            assertThat(tickets(code)).hasSize(2);
            assertThat(quotaEvents(code)).containsExactly(new QuotaEventRow("CREATED", 10, 0, 0));
            resumedLogIds.add(createdLogRequestId(code));
        }
        assertThat(resumedLogIds).doesNotHaveDuplicates().hasSize(4);
        // 恢复完成：主日志 1 + 目标子日志 4 + 场次 4 + 票种 8 = 17。
        assertThat(counts(site).logs()).as("恢复后的日志数量").isEqualTo(17);

        // 再重放一次已完成批次：不再增加任何写入。
        Counts afterResume = counts(site);
        Reply replay = submit(adminToken, preview.path("input"), preview.path("digest").asText(),
                selected, requestId);
        assertThat(replay.status()).isEqualTo(200);
        assertSameBatchView(resumedView, replay.body());
        assertThat(counts(site)).isEqualTo(afterResume);
        assertMasterLog(site, batchId);
    }

    // ------------------------------------------------------------------ 同号异参、摘要与人工取消勾选

    @Test
    void rejectsReusedRequestIdsWithDifferentContentAndStaleDigests() throws Exception {
        String site = attraction("A");
        Map<String, Object> firstInput = input(site, "2032-03-02", "2032-03-02", List.of(2),
                List.of(), standardSlots());
        Map<String, Object> otherInput = input(site, "2032-03-03", "2032-03-03", List.of(3),
                List.of(), List.of(slot("09:00", "11:00", 30, 10, adult())));
        JsonNode firstPreview = previewOk(firstInput);
        JsonNode otherPreview = previewOk(otherInput);
        assertThat(firstPreview.path("digest").asText()).isNotEqualTo(otherPreview.path("digest").asText());

        String requestId = prefix + "same";
        Reply accepted = submit(adminToken, firstPreview.path("input"),
                firstPreview.path("digest").asText(), List.of(1), requestId);
        assertThat(accepted.status()).as("%s", accepted.body()).isIn(200, 201);
        batchIds.add(accepted.body().path("batchId").asText());
        assertThat(accepted.body().path("total").asInt()).isEqualTo(2);
        assertThat(accepted.body().path("created").asInt()).isEqualTo(1);
        assertThat(accepted.body().path("skipped").asInt()).isEqualTo(1);
        assertThat(accepted.body().path("failed").asInt()).isZero();
        assertThat(accepted.body().path("pending").asInt()).isZero();
        assertItem(items(accepted.body()).get(1), "SKIPPED", UNSELECTED);

        Counts afterAccepted = counts(site);
        Reply replay = submit(adminToken, firstPreview.path("input"),
                firstPreview.path("digest").asText(), List.of(1), requestId);
        assertThat(replay.status()).as("%s", replay.body()).isEqualTo(200);
        assertSameBatchView(accepted.body(), replay.body());

        assertConflict(submit(adminToken, otherPreview.path("input"), otherPreview.path("digest").asText(),
                List.of(1), requestId), "REQUEST_CONFLICT");
        assertConflict(submit(adminToken, firstPreview.path("input"), firstPreview.path("digest").asText(),
                List.of(1, 2), requestId), "REQUEST_CONFLICT");
        assertInvalid(submit(adminToken, firstPreview.path("input"), otherPreview.path("digest").asText(),
                List.of(1), prefix + "digest"), 400, "INVALID_INPUT");
        assertInvalid(submit(adminToken, firstPreview.path("input"), firstPreview.path("digest").asText(),
                List.of(99), prefix + "range"), 400, "INVALID_INPUT");
        assertThat(counts(site)).as("冲突请求不得产生任何写入").isEqualTo(afterAccepted);

        Reply unknown = call(get(BATCHES + "/" + prefix + "missing").header("Authorization", adminToken));
        assertThat(unknown.status()).isEqualTo(404);
        assertThat(unknown.body().path("code").asText()).isEqualTo("NOT_FOUND");
    }

    @Test
    void submitRecomputesTargetsAgainstNewRestrictions() throws Exception {
        String site = attraction("A");
        Map<String, Object> input = input(site, "2032-03-02", "2032-03-02", List.of(2), List.of(),
                List.of(slot("09:00", "11:00", 30, 10, adult())));
        JsonNode preview = previewOk(input);
        assertItem(items(preview).get(0), "READY", null);
        Counts before = counts(site);

        // 预览后、提交前发布闭园：旧预览摘要只锁输入，提交必须重算并标为跳过。
        closure(site, "TEMPORARY_CLOSURE", "2032-03-02T10:00:00", "2032-03-02T10:30:00", 1);
        String requestId = prefix + "stale";
        Reply submitted = submit(adminToken, preview.path("input"), preview.path("digest").asText(),
                List.of(1), requestId);
        assertThat(submitted.status()).as("%s", submitted.body()).isIn(200, 201);
        JsonNode view = submitted.body();
        batchIds.add(view.path("batchId").asText());
        assertThat(view.path("total").asInt()).isEqualTo(1);
        assertThat(view.path("created").asInt()).isZero();
        assertThat(view.path("skipped").asInt()).isEqualTo(1);
        assertThat(view.path("failed").asInt()).isZero();
        assertThat(view.path("pending").asInt()).isZero();
        assertItem(items(view).get(0), "SKIPPED", TEMPORARY_CLOSURE);
        assertThat(counts(site).sessions()).isEqualTo(before.sessions());
        assertThat(counts(site).ticketTypes()).isEqualTo(before.ticketTypes());
        assertThat(counts(site).quotaEvents()).isEqualTo(before.quotaEvents());
        assertMasterLog(site, view.path("batchId").asText());
        assertItem(items(previewOk(input)).get(0), "SKIPPED", TEMPORARY_CLOSURE);
    }

    // ------------------------------------------------------------------ 权限与拒绝结构

    @Test
    void restrictsPreviewSubmitAndLookupToAdministrators() throws Exception {
        String site = attraction("A");
        Map<String, Object> input = input(site, "2032-03-02", "2032-03-02", List.of(2), List.of(),
                List.of(slot("09:00", "11:00", 30, 10, adult())));
        JsonNode preview = previewOk(input);
        String digest = preview.path("digest").asText();

        Reply anonymousPreview = preview(null, input);
        assertThat(anonymousPreview.status()).isEqualTo(401);
        assertThat(anonymousPreview.body().path("code").asText()).isEqualTo("UNAUTHENTICATED");
        assertThat(anonymousPreview.cacheControl()).isEqualTo("no-store");

        String visitor = visitor();
        String checker = checker();
        Reply visitorPreview = preview(visitor, input);
        assertThat(visitorPreview.status()).isEqualTo(403);
        assertThat(visitorPreview.body().path("code").asText()).isEqualTo("FORBIDDEN");
        assertThat(preview(checker, input).status()).isEqualTo(403);

        Reply anonymousSubmit = call(post(BATCHES).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(submitBody(preview.path("input"), digest, List.of(1),
                        prefix + "anon"))));
        assertThat(anonymousSubmit.status()).isEqualTo(401);
        assertThat(anonymousSubmit.body().path("code").asText()).isEqualTo("UNAUTHENTICATED");
        Reply visitorSubmit = submit(visitor, preview.path("input"), digest, List.of(1), prefix + "visitor");
        assertThat(visitorSubmit.status()).isEqualTo(403);
        Reply checkerSubmit = submit(checker, preview.path("input"), digest, List.of(1), prefix + "checker");
        assertThat(checkerSubmit.status()).isEqualTo(403);

        Reply accepted = submit(adminToken, preview.path("input"), digest, List.of(1), prefix + "admin");
        assertThat(accepted.status()).as("%s", accepted.body()).isIn(200, 201);
        String batchId = accepted.body().path("batchId").asText();
        batchIds.add(batchId);

        assertThat(call(get(BATCHES + "/" + batchId)).status()).isEqualTo(401);
        assertThat(call(get(BATCHES + "/" + batchId).header("Authorization", visitor)).status()).isEqualTo(403);
        assertThat(call(get(BATCHES + "/" + batchId).header("Authorization", checker)).status()).isEqualTo(403);
        Reply read = call(get(BATCHES + "/" + batchId).header("Authorization", adminToken));
        assertThat(read.status()).isEqualTo(200);
        assertNoStore(read);
        assertSameBatchView(accepted.body(), read.body());

        Reply unknownBatch = call(get(BATCHES + "/" + prefix + "missing").header("Authorization", adminToken));
        assertThat(unknownBatch.status()).isEqualTo(404);
        assertThat(unknownBatch.body().path("code").asText()).isEqualTo("NOT_FOUND");

        // 另一管理员不能回查本账号的批次（账号之间不可互查）。
        String otherAdmin = ("m54a" + suffix).toLowerCase(Locale.ROOT);
        accountNames.add(otherAdmin);
        jdbc.sql("""
                INSERT INTO accounts (username, password_hash, role)
                SELECT :name, password_hash, 'ADMIN' FROM accounts WHERE username = :admin
                """).param("name", otherAdmin).param("admin", ADMIN_USER).update();
        String otherToken = login("/admin/auth/login", otherAdmin, ADMIN_PASSWORD);
        Reply foreignRead = call(get(BATCHES + "/" + batchId).header("Authorization", otherToken));
        assertThat(foreignRead.status()).isEqualTo(404);
        assertThat(foreignRead.body().path("code").asText()).isEqualTo("NOT_FOUND");
        Reply foreignByRequest = call(get(BATCHES + "/by-request/" + prefix + "admin")
                .header("Authorization", otherToken));
        assertThat(foreignByRequest.status()).isEqualTo(404);

        String unknownSite = "M54NO" + suffix;
        Reply unknownAttraction = preview(adminToken, input(unknownSite, "2032-03-02", "2032-03-02",
                List.of(2), List.of(), List.of(slot("09:00", "11:00", 30, 10, adult()))));
        assertThat(unknownAttraction.status()).isEqualTo(404);
        assertThat(unknownAttraction.body().path("code").asText()).isEqualTo("NOT_FOUND");

        Reply badWeekday = preview(adminToken, input(site, "2032-03-02", "2032-03-02", List.of(0),
                List.of(), List.of(slot("09:00", "11:00", 30, 10, adult()))));
        assertInvalid(badWeekday, 400, "INVALID_INPUT");
    }

    // ------------------------------------------------------------------ 并发：单场 vs 批量、批量 vs 批量

    @Test
    void serializesConcurrentSingleSessionCreationAndBatchSubmission() throws Exception {
        String site = attraction("A");
        Map<String, Object> input = input(site, "2032-03-02", "2032-03-02", List.of(2), List.of(),
                List.of(slot("09:00", "11:00", 30, 10, adult(), student())));
        JsonNode preview = previewOk(input);
        String batchRequest = prefix + "race-single";
        String singleCode = "M54" + suffix + "-SINGLE";

        List<Reply> replies = together(
                () -> submit(adminToken, preview.path("input"), preview.path("digest").asText(),
                        List.of(1), batchRequest),
                () -> call(post(API + "/admin/sessions").header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(singleSessionBody(singleCode, site)))));
        Reply batch = replies.get(0);
        Reply single = replies.get(1);
        assertThat(batch.status()).as("%s", batch.body()).isIn(200, 201);
        batchIds.add(batch.body().path("batchId").asText());
        assertThat(single.status()).as("%s", single.body()).isIn(201, 409);

        assertThat(sessionsAt(site, "2032-03-02T09:00:00")).as("同一时段只能有一场").isEqualTo(1);
        assertThat(counts(site).sessions()).isEqualTo(1);
        JsonNode batchItem = items(batch.body()).get(0);
        String winner;
        if (single.status() == 201) {
            assertThat(single.body().path("sessionCode").asText()).isEqualTo(singleCode);
            assertThat(batch.body().path("created").asInt()).isZero();
            assertThat(batch.body().path("skipped").asInt()).isEqualTo(1);
            assertThat(batch.body().path("failed").asInt()).isZero();
            assertItem(batchItem, "SKIPPED", SESSION_EXISTS);
            winner = singleCode;
            assertThat(tickets(winner)).as("单场建场不自动配票种").isEmpty();
        } else {
            assertThat(single.body().path("code").asText()).isEqualTo("SESSION_SLOT_TAKEN");
            assertThat(batch.body().path("created").asInt()).isEqualTo(1);
            assertThat(batch.body().path("skipped").asInt()).isZero();
            assertItem(batchItem, "CREATED", null);
            winner = batchItem.path("sessionCode").asText();
            assertThat(winner).isNotBlank().isNotEqualTo(singleCode);
            assertThat(tickets(winner)).hasSize(2);
        }
        assertThat(quotaEvents(winner)).as("期初流水只能有一条").containsExactly(new QuotaEventRow("CREATED", 10, 0, 0));
    }

    @Test
    void marksTheConcurrentBatchLoserSkippedInsteadOfFailing() throws Exception {
        String site = attraction("A");
        Map<String, Object> input = input(site, "2032-03-02", "2032-03-02", List.of(2), List.of(),
                List.of(slot("09:00", "11:00", 30, 10, adult(), student())));
        JsonNode preview = previewOk(input);
        String requestA = prefix + "race-a";
        String requestB = prefix + "race-b";

        List<Reply> replies = together(
                () -> submit(adminToken, preview.path("input"), preview.path("digest").asText(),
                        List.of(1), requestA),
                () -> submit(adminToken, preview.path("input"), preview.path("digest").asText(),
                        List.of(1), requestB));
        Reply first = replies.get(0);
        Reply second = replies.get(1);
        assertThat(first.status()).as("%s", first.body()).isIn(200, 201);
        assertThat(second.status()).as("%s", second.body()).isIn(200, 201);
        batchIds.add(first.body().path("batchId").asText());
        batchIds.add(second.body().path("batchId").asText());
        assertThat(first.body().path("batchId").asText())
                .isNotEqualTo(second.body().path("batchId").asText());

        assertThat(List.of(first.body().path("created").asInt(), second.body().path("created").asInt()))
                .containsExactlyInAnyOrder(1, 0);
        Reply winner = first.body().path("created").asInt() == 1 ? first : second;
        Reply loser = winner == first ? second : first;
        assertThat(loser.body().path("failed").asInt()).isZero();
        assertThat(loser.body().path("skipped").asInt()).isEqualTo(1);
        assertThat(loser.body().path("pending").asInt()).isZero();
        assertItem(items(loser.body()).get(0), "SKIPPED", SESSION_EXISTS);
        assertItem(items(winner.body()).get(0), "CREATED", null);

        String sessionCode = items(winner.body()).get(0).path("sessionCode").asText();
        assertThat(sessionsAt(site, "2032-03-02T09:00:00")).isEqualTo(1);
        assertThat(counts(site).sessions()).isEqualTo(1);
        assertThat(tickets(sessionCode)).hasSize(2);
        assertThat(quotaEvents(sessionCode)).containsExactly(new QuotaEventRow("CREATED", 10, 0, 0));

        for (Reply reply : List.of(first, second)) {
            Reply got = call(get(BATCHES + "/" + reply.body().path("batchId").asText())
                    .header("Authorization", adminToken));
            assertThat(got.status()).as("%s", got.body()).isEqualTo(200);
            assertNoStore(got);
            assertSameBatchView(reply.body(), got.body());
        }
    }

    // ------------------------------------------------------------------ HTTP 与 JSON 辅助

    private Reply preview(String token, Object body) throws Exception {
        MockHttpServletRequestBuilder request = post(PREVIEW)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
        if (token != null) {
            request.header("Authorization", token);
        }
        return call(request);
    }

    private JsonNode previewOk(Object body) throws Exception {
        Reply reply = preview(adminToken, body);
        assertThat(reply.status()).as("预览响应 %s", reply.body()).isEqualTo(200);
        assertNoStore(reply);
        return reply.body();
    }

    private Reply submit(String token, JsonNode input, String digest, List<Integer> selected,
                         String requestId) throws Exception {
        Reply reply = call(post(BATCHES).header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(submitBody(input, digest, selected, requestId))));
        assertNoStore(reply);
        return reply;
    }

    private static void assertNoStore(Reply reply) {
        assertThat(reply.cacheControl()).isEqualTo("no-store");
    }

    private Map<String, Object> submitBody(JsonNode input, String digest, List<Integer> selected,
                                           String requestId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("input", input);
        body.put("digest", digest);
        body.put("selected", selected);
        body.put("requestId", requestId);
        return body;
    }

    private Reply call(MockHttpServletRequestBuilder request) throws Exception {
        MvcResult result = mvc.perform(request).andReturn();
        byte[] content = result.getResponse().getContentAsByteArray();
        JsonNode body = content.length == 0 ? json.nullNode() : json.readTree(content);
        return new Reply(result.getResponse().getStatus(), body, result.getResponse().getHeader("Cache-Control"));
    }

    private String login(String endpoint, String username, String password) throws Exception {
        Reply reply = call(post(API + endpoint).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("username", username, "password", password))));
        assertThat(reply.status()).as("登录 %s 响应 %s", username, reply.body()).isEqualTo(200);
        return "Bearer " + reply.body().path("token").asText();
    }

    private String visitor() throws Exception {
        String username = ("m54v" + suffix + "a").toLowerCase(Locale.ROOT);
        accountNames.add(username);
        Reply registered = call(post(API + "/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("username", username, "password", VISITOR_PASSWORD))));
        assertThat(registered.status()).as("注册游客 %s", registered.body()).isEqualTo(201);
        return login("/auth/login", username, VISITOR_PASSWORD);
    }

    private String checker() throws Exception {
        String username = ("m54c" + suffix + "a").toLowerCase(Locale.ROOT);
        accountNames.add(username);
        Reply created = call(post(API + "/admin/checkers").header("Authorization", adminToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("requestId", prefix + "checker",
                        "username", username, "password", CHECKER_PASSWORD, "attractionCodes", List.of()))));
        assertThat(created.status()).as("创建核销员 %s", created.body()).isEqualTo(201);
        return login("/checker/auth/login", username, CHECKER_PASSWORD);
    }

    private static void assertInvalid(Reply reply, int status, String code) {
        assertThat(reply.status()).as("%s", reply.body()).isEqualTo(status);
        assertThat(reply.body().path("code").asText()).isEqualTo(code);
        assertThat(reply.cacheControl()).isEqualTo("no-store");
    }

    private static void assertConflict(Reply reply, String code) {
        assertInvalid(reply, 409, code);
    }

    private static void assertItem(JsonNode item, String status, String reason) {
        assertThat(item.path("status").asText()).as("条目 %s", item).isEqualTo(status);
        if (reason == null) {
            assertThat(item.path("reason").isMissingNode() || item.path("reason").isNull()
                    || item.path("reason").asText().isEmpty()).as("条目 %s", item).isTrue();
        } else {
            assertThat(item.path("reason").asText()).as("条目 %s", item).isEqualTo(reason);
        }
    }

    private static List<JsonNode> items(JsonNode view) {
        List<JsonNode> list = new ArrayList<>();
        view.path("items").forEach(list::add);
        return list;
    }

    private static List<String> statuses(JsonNode view) {
        List<String> values = new ArrayList<>();
        for (JsonNode item : view.path("items")) {
            values.add(item.path("status").asText());
        }
        return values;
    }

    private static List<String> strings(JsonNode array) {
        List<String> values = new ArrayList<>();
        for (JsonNode item : array) {
            values.add(item.asText());
        }
        return values;
    }

    private static String pad(String value, int length) {
        assertThat(value.length()).isLessThanOrEqualTo(length);
        return value + "x".repeat(length - value.length());
    }

    // ------------------------------------------------------------------ 夹具与数据库断言

    private String attraction(String label) {
        String code = ("M54" + suffix + label).toUpperCase(Locale.ROOT);
        jdbc.sql("INSERT INTO attractions (code, name, region) VALUES (:code, :name, 'M5.4 隔离测试区')")
                .param("code", code).param("name", "M5.4 " + label + " 测试景点").update();
        attractionCodes.add(code);
        return code;
    }

    private static Map<String, Object> input(String site, String from, String to, List<Integer> weekdays,
                                             List<String> excludedDates, List<Map<String, Object>> slots) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("attractionCode", site);
        input.put("from", from);
        input.put("to", to);
        input.put("weekdays", weekdays);
        input.put("excludedDates", excludedDates);
        input.put("slots", slots);
        return input;
    }

    private static List<Map<String, Object>> standardSlots() {
        return List.of(
                slot("09:00", "11:00", 30, 10, adult(), student()),
                slot("13:00", "15:00", 30, 10, adult(), student()));
    }

    @SafeVarargs
    private static Map<String, Object> slot(String start, String end, int cutoffMinutes, int capacity,
                                            Map<String, Object>... tickets) {
        Map<String, Object> slot = new LinkedHashMap<>();
        slot.put("start", start);
        slot.put("end", end);
        slot.put("cutoffMinutes", cutoffMinutes);
        slot.put("capacity", capacity);
        slot.put("tickets", List.of(tickets));
        return slot;
    }

    private static Map<String, Object> adult() {
        return ticket("ADULT", "普通票", 8000, "FULL_REFUND_BEFORE_START");
    }

    private static Map<String, Object> student() {
        return ticket("STUDENT", "学生票", 4000, "NO_REFUND");
    }

    private static Map<String, Object> ticket(String code, String name, int unitPriceFen, String policy) {
        Map<String, Object> ticket = new LinkedHashMap<>();
        ticket.put("code", code);
        ticket.put("name", name);
        ticket.put("unitPriceFen", unitPriceFen);
        ticket.put("refundPolicyCode", policy);
        return ticket;
    }

    private String seedSession(String site, String label, String startText, int minutes, int capacity,
                               int reserved, int sold, List<Map<String, Object>> tickets) {
        String code = ("M54" + suffix + "-" + label).toUpperCase(Locale.ROOT);
        LocalDateTime start = LocalDateTime.parse(startText);
        LocalDateTime end = start.plusMinutes(minutes);
        jdbc.sql("""
                INSERT INTO visit_sessions (code, attraction_id, starts_at, ends_at, sales_cutoff_at, capacity)
                SELECT :code, id, :starts, :ends, :cutoff, :capacity FROM attractions WHERE code = :site
                """).param("code", code).param("starts", start).param("ends", end)
                .param("cutoff", start.minusMinutes(30)).param("capacity", capacity).param("site", site).update();
        jdbc.sql("UPDATE visit_sessions SET reserved_count = :reserved, sold_count = :sold WHERE code = :code")
                .param("reserved", reserved).param("sold", sold).param("code", code).update();
        insertTickets(code, tickets);
        jdbc.sql("""
                INSERT INTO session_quota_events (
                    session_id, event_kind, occurred_at_utc, capacity, reserved_count, sold_count
                )
                SELECT id, 'BASELINE', :occurred, capacity, reserved_count, sold_count
                FROM visit_sessions WHERE code = :code
                """).param("occurred", LocalDateTime.ofInstant(NOW, ZoneOffset.UTC)).param("code", code).update();
        return code;
    }

    private void insertTickets(String sessionCode, List<Map<String, Object>> tickets) {
        for (Map<String, Object> ticket : tickets) {
            String policy = (String) ticket.get("refundPolicyCode");
            jdbc.sql("""
                    INSERT INTO session_ticket_types (
                        session_id, code, name, unit_price_fen, refund_rule, refund_policy_code
                    )
                    SELECT id, :code, :name, :price, :rule, :policy FROM visit_sessions WHERE code = :session
                    """).param("code", ticket.get("code")).param("name", ticket.get("name"))
                    .param("price", ticket.get("unitPriceFen")).param("rule", refundRule(policy))
                    .param("policy", policy).param("session", sessionCode).update();
        }
    }

    private static String refundRule(String policy) {
        return "NO_REFUND".equals(policy) ? "不可退" : "场次开始前且整单未核销，可申请整单退票。";
    }

    private void closure(String site, String kind, String startText, String endText, int version) {
        jdbc.sql("""
                INSERT INTO attraction_closures (
                    attraction_id, kind, starts_at, ends_at, published_at_utc, reason, notice, version
                )
                SELECT id, :kind, :starts, :ends, :published, 'M5.4 测试原因', 'M5.4 测试公告', :version
                FROM attractions WHERE code = :site
                """).param("kind", kind).param("starts", LocalDateTime.parse(startText))
                .param("ends", LocalDateTime.parse(endText))
                .param("published", LocalDateTime.ofInstant(NOW, ZoneOffset.UTC))
                .param("version", version).param("site", site).update();
    }

    private Map<String, Object> singleSessionBody(String code, String site) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("requestId", prefix + "single");
        body.put("sessionCode", code);
        body.put("attractionCode", site);
        body.put("startsAt", "2032-03-02T09:00:00+08:00");
        body.put("endsAt", "2032-03-02T11:00:00+08:00");
        body.put("salesCutoffAt", "2032-03-02T08:30:00+08:00");
        body.put("capacity", 10);
        body.put("reason", "M5.4 并发单场验证");
        return body;
    }

    // ------------------------------------------------------------------ 触发器（中间失败注入）

    private String triggerName(String label) {
        return "m54_" + suffix.toLowerCase(Locale.ROOT) + "_" + label;
    }

    private void createTrigger(String name, String table, String body) {
        jdbc.sql("DROP TRIGGER IF EXISTS `" + name + "`").update();
        jdbc.sql("CREATE TRIGGER `" + name + "` BEFORE INSERT ON `" + table + "` FOR EACH ROW " + body).update();
        triggers.add(name);
    }

    private void dropTrigger(String name) {
        jdbc.sql("DROP TRIGGER IF EXISTS `" + name + "`").update();
        triggers.remove(name);
    }

    private void dropTriggers() {
        for (String name : new ArrayList<>(triggers)) {
            jdbc.sql("DROP TRIGGER IF EXISTS `" + name + "`").update();
        }
        triggers.clear();
    }

    private static String quotaTriggerBody(long attractionId, LocalDateTime startsAt) {
        return "BEGIN IF NEW.event_kind = 'CREATED' AND EXISTS (SELECT 1 FROM visit_sessions s"
                + " WHERE s.id = NEW.session_id AND s.attraction_id = " + attractionId
                + " AND s.starts_at = '" + SQL_TIME.format(startsAt) + "') THEN"
                + " SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'M54 injected quota failure'; END IF; END";
    }

    private static String ticketTriggerBody(long attractionId, LocalDateTime startsAt) {
        return "BEGIN IF NEW.code = 'STUDENT' AND EXISTS (SELECT 1 FROM visit_sessions s"
                + " WHERE s.id = NEW.session_id AND s.attraction_id = " + attractionId
                + " AND s.starts_at = '" + SQL_TIME.format(startsAt) + "') THEN"
                + " SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'M54 injected ticket failure'; END IF; END";
    }

    // ------------------------------------------------------------------ 数据库复核

    private long attractionId(String site) {
        return jdbc.sql("SELECT id FROM attractions WHERE code = :code").param("code", site)
                .query(Long.class).single();
    }

    private SessionRow session(String code) {
        return jdbc.sql("""
                SELECT code, starts_at, ends_at, sales_cutoff_at, capacity, reserved_count, sold_count, available_count
                FROM visit_sessions WHERE code = :code
                """).param("code", code).query((rs, index) -> sessionRow(rs)).single();
    }

    private static SessionRow sessionRow(ResultSet rs) throws SQLException {
        return new SessionRow(rs.getString("code"),
                rs.getObject("starts_at", LocalDateTime.class),
                rs.getObject("ends_at", LocalDateTime.class),
                rs.getObject("sales_cutoff_at", LocalDateTime.class),
                rs.getInt("capacity"), rs.getInt("reserved_count"), rs.getInt("sold_count"),
                rs.getInt("available_count"));
    }

    private List<TicketRow> tickets(String sessionCode) {
        return jdbc.sql("""
                SELECT t.code, t.name, t.unit_price_fen, t.refund_rule, t.refund_policy_code
                FROM session_ticket_types t JOIN visit_sessions s ON s.id = t.session_id
                WHERE s.code = :code ORDER BY t.id
                """).param("code", sessionCode)
                .query((rs, index) -> new TicketRow(rs.getString("code"), rs.getString("name"),
                        rs.getInt("unit_price_fen"), rs.getString("refund_rule"),
                        rs.getString("refund_policy_code"))).list();
    }

    private List<QuotaEventRow> quotaEvents(String sessionCode) {
        return jdbc.sql("""
                SELECT e.event_kind, e.capacity, e.reserved_count, e.sold_count
                FROM session_quota_events e JOIN visit_sessions s ON s.id = e.session_id
                WHERE s.code = :code ORDER BY e.id
                """).param("code", sessionCode)
                .query((rs, index) -> new QuotaEventRow(rs.getString("event_kind"), rs.getInt("capacity"),
                        rs.getInt("reserved_count"), rs.getInt("sold_count"))).list();
    }

    private long logsForSession(String sessionCode) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM operation_logs
                WHERE entity_type = 'VISIT_SESSION' AND entity_ref = :code
                """).param("code", sessionCode).query(Long.class).single();
    }

    private long sessionsAt(String site, String startText) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM visit_sessions s JOIN attractions a ON a.id = s.attraction_id
                WHERE a.code = :code AND s.starts_at = :starts
                """).param("code", site).param("starts", LocalDateTime.parse(startText))
                .query(Long.class).single();
    }

    private Counts counts(String site) {
        long id = attractionId(site);
        long sessions = jdbc.sql("SELECT COUNT(*) FROM visit_sessions WHERE attraction_id = :id")
                .param("id", id).query(Long.class).single();
        long types = jdbc.sql("""
                SELECT COUNT(*) FROM session_ticket_types t
                JOIN visit_sessions s ON s.id = t.session_id WHERE s.attraction_id = :id
                """).param("id", id).query(Long.class).single();
        long events = jdbc.sql("""
                SELECT COUNT(*) FROM session_quota_events e
                JOIN visit_sessions s ON s.id = e.session_id WHERE s.attraction_id = :id
                """).param("id", id).query(Long.class).single();
        long logs = jdbc.sql("SELECT COUNT(*) FROM operation_logs WHERE attraction_id = :id")
                .param("id", id).query(Long.class).single();
        return new Counts(sessions, types, events, logs);
    }

    /**
     * 只清理 V20 已知的两张批次表，且只按本次样本的 attraction_id 限定范围：
     * 先通过 session_batches 归属删 session_batch_items，再删 session_batches 本身。
     * 不对未知表执行任何动态 DELETE。
     */
    private void deleteOwnBatchRows(long attractionId) {
        jdbc.sql("""
                DELETE i FROM session_batch_items i
                JOIN session_batches b ON b.id = i.batch_id
                WHERE b.attraction_id = :attractionId
                """).param("attractionId", attractionId).update();
        jdbc.sql("DELETE FROM session_batches WHERE attraction_id = :attractionId")
                .param("attractionId", attractionId).update();
    }

    // ------------------------------------------------------------------ 日志、视图与日历断言

    private void assertMasterLog(String site, String batchId) {
        String logRequestId = "B-" + batchId;
        assertThat(logRequestId.length()).isLessThanOrEqualTo(64);
        List<String> actions = jdbc.sql("""
                SELECT action FROM operation_logs
                WHERE actor_username = :actor AND request_id = :request
                  AND entity_type = 'SESSION_BATCH' AND entity_ref = :batch AND attraction_id = :aid
                """).param("actor", ADMIN_USER).param("request", logRequestId).param("batch", batchId)
                .param("aid", attractionId(site)).query(String.class).list();
        assertThat(actions).as("批次主日志").containsExactly(MASTER_ACTION);
    }

    private List<String> itemLogRequestIds(String batchId) {
        return jdbc.sql("""
                SELECT request_id FROM operation_logs
                WHERE actor_username = :actor AND action = :action
                  AND entity_type = 'SESSION_BATCH' AND entity_ref = :batch
                ORDER BY request_id
                """).param("actor", ADMIN_USER).param("action", ITEM_ACTION).param("batch", batchId)
                .query(String.class).list();
    }

    private long ticketLogCount(String sessionCode) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM operation_logs
                WHERE entity_type = 'TICKET_TYPE' AND action = 'TICKET_TYPE_CREATED'
                  AND entity_ref LIKE :pattern
                """).param("pattern", sessionCode + "/%").query(Long.class).single();
    }

    private String createdLogRequestId(String sessionCode) {
        List<String> ids = jdbc.sql("""
                SELECT request_id FROM operation_logs
                WHERE actor_username = :actor AND action = :action
                  AND entity_type = 'VISIT_SESSION' AND entity_ref = :session
                """).param("actor", ADMIN_USER).param("action", CREATED_ACTION)
                .param("session", sessionCode).query(String.class).list();
        assertThat(ids).as("场次 %s 的创建子日志", sessionCode).hasSize(1);
        return ids.get(0);
    }

    private static void assertSameBatchView(JsonNode expected, JsonNode actual) {
        assertThat(actual.path("input")).as("回查 input").isEqualTo(expected.path("input"));
        assertThat(actual.path("digest").asText()).isEqualTo(expected.path("digest").asText());
        assertThat(actual.path("batchId").asText()).isEqualTo(expected.path("batchId").asText());
        for (String field : List.of("total", "created", "skipped", "failed", "pending")) {
            assertThat(actual.path(field).asInt()).as("回查 %s", field).isEqualTo(expected.path(field).asInt());
        }
        assertThat(actual.path("items")).as("回查 items").isEqualTo(expected.path("items"));
    }

    private void assertCalendarDay(String site, int dayOfMonth, int expectedSessions, long expectedAvailable)
            throws Exception {
        Reply reply = call(get(API + "/attractions/{code}/calendar", site).param("month", "2032-03"));
        assertThat(reply.status()).as("%s", reply.body()).isEqualTo(200);
        assertThat(reply.cacheControl()).isEqualTo("no-store");
        String dateText = String.format(Locale.ROOT, "2032-03-%02d", dayOfMonth);
        JsonNode day = null;
        for (JsonNode candidate : reply.body().path("days")) {
            if (dateText.equals(candidate.path("date").asText())) {
                day = candidate;
            }
        }
        assertThat(day).as("日历缺少 %s", dateText).isNotNull();
        assertThat(day.path("status").asText()).isEqualTo("AVAILABLE");
        assertThat(day.path("availableSessionCount").asInt()).isEqualTo(expectedSessions);
        assertThat(day.path("available").asLong()).isEqualTo(expectedAvailable);
        assertThat(day.path("minPriceFen").asInt()).isEqualTo(4000);

        LocalDate date = LocalDate.of(2032, 3, dayOfMonth);
        List<SessionRow> stored = jdbc.sql("""
                SELECT s.code, s.starts_at, s.ends_at, s.sales_cutoff_at,
                       s.capacity, s.reserved_count, s.sold_count, s.available_count
                FROM visit_sessions s JOIN attractions a ON a.id = s.attraction_id
                WHERE a.code = :code AND s.starts_at >= :from AND s.starts_at < :to
                ORDER BY s.starts_at, s.code
                """).param("code", site).param("from", date.atStartOfDay())
                .param("to", date.plusDays(1).atStartOfDay()).query((rs, index) -> sessionRow(rs)).list();
        JsonNode sessions = day.path("sessions");
        assertThat(sessions.size()).as("日历场次数与落库一致").isEqualTo(stored.size()).isEqualTo(expectedSessions);
        for (int i = 0; i < stored.size(); i++) {
            JsonNode listed = sessions.get(i);
            SessionRow row = stored.get(i);
            assertThat(listed.path("sessionCode").asText()).isEqualTo(row.code());
            assertThat(OffsetDateTime.parse(listed.path("startsAt").asText()).toLocalDateTime())
                    .isEqualTo(row.startsAt());
            assertThat(OffsetDateTime.parse(listed.path("endsAt").asText()).toLocalDateTime())
                    .isEqualTo(row.endsAt());
            assertThat(listed.path("status").asText()).isEqualTo("AVAILABLE");
            assertThat(listed.path("available").asInt()).isEqualTo(row.available());
            assertThat(listed.path("ticketTypes").size()).as("每个新场两组票价").isEqualTo(2);
        }
    }

    // ------------------------------------------------------------------ 并发工具

    private static List<Reply> together(Callable<Reply> first, Callable<Reply> second) throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            var left = pool.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                return first.call();
            });
            var right = pool.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                return second.call();
            });
            return List.of(left.get(20, TimeUnit.SECONDS), right.get(20, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
        }
    }

    // ------------------------------------------------------------------ 值对象

    private record Reply(int status, JsonNode body, String cacheControl) { }

    private record SessionRow(String code, LocalDateTime startsAt, LocalDateTime endsAt,
                              LocalDateTime salesCutoffAt, int capacity, int reserved, int sold,
                              int available) { }

    private record TicketRow(String code, String name, int unitPriceFen, String refundRule,
                             String refundPolicyCode) { }

    private record QuotaEventRow(String kind, int capacity, int reserved, int sold) { }

    private record Counts(long sessions, long ticketTypes, long quotaEvents, long logs) { }
}
