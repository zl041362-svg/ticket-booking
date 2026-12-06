package cn.edu.sunshine.ticketbooking.catalog;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.sql.DataSource;

import cn.edu.sunshine.ticketbooking.catalog.SessionQuotaCommands.Adjustment;
import cn.edu.sunshine.ticketbooking.catalog.SessionQuotaCommands.NewSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.EncodedResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"spring.datasource.url=jdbc:mysql://127.0.0.1:3306/ticket_booking_test",
                "ticketing.close.scan-enabled=false"}
)
@ActiveProfiles("local")
@EnabledIfEnvironmentVariable(named = "TICKET_BOOKING_VERIFY_DB", matches = "true")
class SessionQuotaIntegrationTest {

    private static final String DEMO_CODE = "DEMO-AM-001";
    private static final String TEST_CODE = "QA-QUOTA-HISTORY";
    private static final Instant MIDNIGHT_BEIJING = Instant.parse("2029-12-31T16:00:00Z");

    @Autowired
    JdbcClient jdbc;

    @Autowired
    DataSource dataSource;

    @Autowired
    SessionQuotaCommands commands;

    @Autowired
    SessionQuotaHistory history;

    @Autowired
    PlatformTransactionManager transactions;

    @MockitoBean
    Clock clock;

    @Test
    @Transactional
    void recordsOpeningAndKeepsThePreviousDaysQuota() {
        assertThat(createTestSessionAt(MIDNIGHT_BEIJING.minusSeconds(1)))
                .isEqualTo(new SessionQuota(6, 0, 0));

        when(clock.instant()).thenReturn(MIDNIGHT_BEIJING);
        Adjustment first = new Adjustment(TEST_CODE, "change-1", "test-operator", "调额验证", 5);
        assertThat(commands.adjust(first).available()).isEqualTo(5);
        assertThat(history.findBefore(TEST_CODE, MIDNIGHT_BEIJING.minusSeconds(1))).isEmpty();
        assertThat(history.findBefore(TEST_CODE, MIDNIGHT_BEIJING))
                .contains(new SessionQuota(6, 0, 0));
        assertThat(history.findBefore(TEST_CODE, MIDNIGHT_BEIJING.plusNanos(1)))
                .contains(new SessionQuota(5, 0, 0));

        when(clock.instant()).thenReturn(MIDNIGHT_BEIJING.plusSeconds(1));
        Adjustment second = new Adjustment(TEST_CODE, "change-2", "test-operator", "再调一次", 8);
        assertThat(commands.adjust(second).available()).isEqualTo(8);
        assertThat(commands.adjust(first)).isEqualTo(new SessionQuota(5, 0, 0));
        assertThat(currentCapacity(TEST_CODE)).isEqualTo(8);
        assertThat(eventCount(TEST_CODE)).isEqualTo(3);
    }

    @Test
    @Transactional
    void preventsAClockRollbackFromChangingAnEarlierClose() {
        createTestSessionAt(MIDNIGHT_BEIJING.minusSeconds(10));

        when(clock.instant()).thenReturn(MIDNIGHT_BEIJING);
        Adjustment first = new Adjustment(TEST_CODE, "first", "qa", "首次调额", 5);
        assertThat(commands.adjust(first)).isEqualTo(new SessionQuota(5, 0, 0));

        when(clock.instant()).thenReturn(MIDNIGHT_BEIJING.minusSeconds(1));
        assertThat(commands.adjust(first)).isEqualTo(new SessionQuota(5, 0, 0));
        Adjustment second = new Adjustment(TEST_CODE, "second", "qa", "再次调额", 7);
        assertThatIllegalStateException().isThrownBy(() -> commands.adjust(second))
                .withMessageContaining("系统时间早于最近的票额记录");
        assertThat(currentCapacity(TEST_CODE)).isEqualTo(5);
        assertThat(eventCount(TEST_CODE)).isEqualTo(2);

        when(clock.instant()).thenReturn(MIDNIGHT_BEIJING);
        assertThat(commands.adjust(second)).isEqualTo(new SessionQuota(7, 0, 0));
        assertThat(history.findBefore(TEST_CODE, MIDNIGHT_BEIJING))
                .contains(new SessionQuota(6, 0, 0));
        assertThat(history.findBefore(TEST_CODE, MIDNIGHT_BEIJING.plusNanos(1)))
                .contains(new SessionQuota(7, 0, 0));
    }

    @Test
    void leavesTheCapacityUnchangedWhenTheClockPredatesTheBaseline() {
        int capacityBefore = currentCapacity(DEMO_CODE);
        int eventsBefore = eventCount(DEMO_CODE);
        when(clock.instant()).thenReturn(Instant.EPOCH);

        assertThatIllegalStateException().isThrownBy(() -> commands.adjust(
                new Adjustment(DEMO_CODE, "early-clock", "qa", "验证时钟回拨", capacityBefore + 1)))
                .withMessageContaining("系统时间早于最近的票额记录");

        assertThat(currentCapacity(DEMO_CODE)).isEqualTo(capacityBefore);
        assertThat(eventCount(DEMO_CODE)).isEqualTo(eventsBefore);
    }

    @Test
    void replaysAnAdjustmentCommittedAfterTheRetryOpenedItsSnapshot() throws Exception {
        createTestSessionAt(MIDNIGHT_BEIJING.minusSeconds(1));
        when(clock.instant()).thenReturn(MIDNIGHT_BEIJING);
        Adjustment request = new Adjustment(TEST_CODE, "concurrent-retry", "qa", "并发重试", 5);
        var transaction = new TransactionTemplate(transactions);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        transaction.setTimeout(10);
        var rendezvous = new CyclicBarrier(2);
        var worker = Executors.newSingleThreadExecutor();

        try {
            var retry = worker.submit(() -> transaction.execute(status -> {
                assertThat(currentCapacity(TEST_CODE)).isEqualTo(6);
                meet(rendezvous);
                meet(rendezvous);
                return commands.adjust(request);
            }));
            meet(rendezvous);
            SessionQuota first = commands.adjust(request);
            meet(rendezvous);

            assertThat(retry.get(12, TimeUnit.SECONDS)).isEqualTo(first);
            assertThat(history.findBefore(TEST_CODE, MIDNIGHT_BEIJING.plusNanos(1)))
                    .contains(new SessionQuota(5, 0, 0));
            assertThat(currentCapacity(TEST_CODE)).isEqualTo(5);
            assertThat(eventCount(TEST_CODE)).isEqualTo(2);
        } finally {
            worker.shutdownNow();
            assertThat(worker.awaitTermination(12, TimeUnit.SECONDS)).isTrue();
            transaction.executeWithoutResult(status -> {
                jdbc.sql("""
                        DELETE e FROM session_quota_events e
                        JOIN visit_sessions s ON s.id = e.session_id WHERE s.code = :code
                        """).param("code", TEST_CODE).update();
                jdbc.sql("DELETE FROM visit_sessions WHERE code = :code").param("code", TEST_CODE).update();
            });
        }
    }

    @Test
    @Transactional
    void rejectsConflictingContentAndCapacityBelowAllocatedTickets() {
        createTestSessionAt(MIDNIGHT_BEIJING);
        jdbc.sql("""
                UPDATE visit_sessions SET reserved_count = 2, sold_count = 1 WHERE code = :code
                """).param("code", TEST_CODE).update();

        assertThat(commands.adjust(new Adjustment(TEST_CODE, "floor", "qa", "调整至下限", 3)))
                .isEqualTo(new SessionQuota(3, 2, 1));
        assertThatIllegalArgumentException().isThrownBy(() ->
                commands.adjust(new Adjustment(TEST_CODE, "floor", "qa", "修改请求内容", 5)));
        assertThatIllegalArgumentException().isThrownBy(() ->
                commands.adjust(new Adjustment(TEST_CODE, "too-low", "qa", "低于已分配票额", 2)));
        assertThatIllegalArgumentException().isThrownBy(() ->
                commands.adjust(new Adjustment(TEST_CODE, "unchanged", "qa", "相同上限", 3)));
        assertThat(currentCapacity(TEST_CODE)).isEqualTo(3);
        assertThat(eventCount(TEST_CODE)).isEqualTo(2);
    }

    @Test
    void rollsBackTheCapacityIfWritingHistoryFails() {
        int capacityBefore = currentCapacity(DEMO_CODE);
        int eventsBefore = eventCount(DEMO_CODE);
        // MySQL DATETIME supports years up to 9999, so the history insert must fail.
        when(clock.instant()).thenReturn(Instant.parse("+10000-01-01T00:00:00Z"));

        assertThatThrownBy(() ->
                commands.adjust(new Adjustment(DEMO_CODE, "failed-write", "qa", "验证事务回滚", capacityBefore + 1)))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("INSERT INTO session_quota_events");

        assertThat(currentCapacity(DEMO_CODE)).isEqualTo(capacityBefore);
        assertThat(eventCount(DEMO_CODE)).isEqualTo(eventsBefore);
    }

    @Test
    @Transactional
    void recordsAnOpeningForANewSeedSessionOnlyOnce() {
        // Free the seed code and its unique time slot inside the test transaction.
        jdbc.sql("""
                UPDATE visit_sessions SET code = 'QA-OLD-SEED',
                    starts_at = DATE_ADD(starts_at, INTERVAL 7 DAY),
                    ends_at = DATE_ADD(ends_at, INTERVAL 7 DAY),
                    sales_cutoff_at = DATE_ADD(sales_cutoff_at, INTERVAL 7 DAY)
                WHERE code = :code
                """).param("code", DEMO_CODE).update();

        runSeed("R__demo_catalog_seed.sql");
        runSeed("R__record_seed_session_quota.sql");
        runSeed("R__record_seed_session_quota.sql");

        assertThat(eventCount(DEMO_CODE)).isEqualTo(1);
        assertThat(jdbc.sql("""
                SELECT e.event_kind FROM session_quota_events e
                JOIN visit_sessions s ON s.id = e.session_id WHERE s.code = :code
                """).param("code", DEMO_CODE).query(String.class).single()).isEqualTo("CREATED");
        assertThat(history.findBefore(DEMO_CODE, Instant.now().plusSeconds(60)))
                .contains(new SessionQuota(6, 0, 0));
    }

    private SessionQuota createTestSessionAt(Instant createdAt) {
        long attractionId = jdbc.sql("SELECT id FROM attractions WHERE code = 'QINGLAN'")
                .query(Long.class).single();
        LocalDateTime startsAt = LocalDateTime.parse("2030-01-02T10:00:00");
        when(clock.instant()).thenReturn(createdAt);
        return commands.create(new NewSession(TEST_CODE, attractionId, startsAt,
                startsAt.plusHours(1), startsAt.minusMinutes(5), 6, "qa"));
    }

    private static void meet(CyclicBarrier rendezvous) {
        try {
            rendezvous.await(8, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("等待另一个测试事务时被中断", interrupted);
        } catch (BrokenBarrierException | TimeoutException failure) {
            throw new AssertionError("测试事务未能同步", failure);
        }
    }

    private void runSeed(String filename) {
        var connection = DataSourceUtils.getConnection(dataSource);
        try {
            var source = new ClassPathResource("db/local/" + filename);
            ScriptUtils.executeSqlScript(connection, new EncodedResource(source, StandardCharsets.UTF_8));
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    private int currentCapacity(String code) {
        return jdbc.sql("SELECT capacity FROM visit_sessions WHERE code = :code")
                .param("code", code).query(Integer.class).single();
    }

    private int eventCount(String code) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM session_quota_events e
                JOIN visit_sessions s ON s.id = e.session_id WHERE s.code = :code
                """).param("code", code).query(Integer.class).single();
    }
}
