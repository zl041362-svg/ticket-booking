package cn.edu.sunshine.ticketbooking.report;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import cn.edu.sunshine.ticketbooking.catalog.VisitSessionCode;
import cn.edu.sunshine.ticketbooking.report.ReportReader.Window;
import cn.edu.sunshine.ticketbooking.report.ReportViews.Detail;
import cn.edu.sunshine.ticketbooking.report.ReportViews.EventBounds;
import cn.edu.sunshine.ticketbooking.report.ReportViews.Mode;
import cn.edu.sunshine.ticketbooking.report.ReportViews.QuotaStatus;
import cn.edu.sunshine.ticketbooking.report.ReportViews.Result;
import cn.edu.sunshine.ticketbooking.report.ReportViews.Session;
import cn.edu.sunshine.ticketbooking.report.ReportViews.Snapshot;
import cn.edu.sunshine.ticketbooking.report.ReportViews.Summary;
import cn.edu.sunshine.ticketbooking.report.ReportViews.Totals;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static cn.edu.sunshine.ticketbooking.report.ReportReader.BEIJING;
import static cn.edu.sunshine.ticketbooking.report.ReportReader.FIRST_DATE;

@Service
class ReportService {
    private static final LocalDateTime AFTER_LAST_VISIT = LocalDateTime.of(9999, 12, 31, 23, 59, 59, 999_999_000);
    private static final TypeReference<Map<String, EventBounds>> BOUNDS = new TypeReference<>() { };
    private final JdbcClient jdbc;
    private final ReportReader reader;
    private final ReportWriteGate gate;
    private final ObjectMapper json;
    private final Clock clock;

    ReportService(JdbcClient jdbc, ReportReader reader, ReportWriteGate gate, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.reader = reader;
        this.gate = gate;
        this.json = json;
        this.clock = clock;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Result query(Mode mode, LocalDate date, String attractionCode, String sessionCode, int page) {
        return query(mode, date, scope(attractionCode, sessionCode), now(), page, null);
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public Result close(LocalDate date, String attractionCode, String sessionCode, long adminId) {
        if (now().isBefore(dayStart(date.plusDays(1)).toInstant())) {
            throw TicketingException.conflict("REPORT_DAY_OPEN", "这一天尚未结束，暂不能确认收盘");
        }
        // Obtain the lock before the first consistent read establishes the InnoDB snapshot.
        gate.enterClose();
        return query(Mode.AS_OF, date, scope(attractionCode, sessionCode), now(), 1, adminId);
    }

    private Result query(Mode mode, LocalDate date, Scope scope, Instant now, int page, Long confirmingAdmin) {
        OffsetDateTime from = dayStart(date);
        OffsetDateTime midnight = dayStart(date.plusDays(1));
        LocalDateTime nowLocal = LocalDateTime.ofInstant(now, BEIJING);
        Instant effective = mode == Mode.AS_OF && !now.isBefore(midnight.toInstant()) ? midnight.toInstant() : now;
        Instant end = switch (mode) {
            case TRADE -> midnight.toInstant();
            case VISIT -> now.plus(1, ChronoUnit.MICROS);
            case AS_OF -> effective.equals(now) && now.isBefore(midnight.toInstant())
                    ? effective.plus(1, ChronoUnit.MICROS) : effective;
        };
        Window window = new Window(scope.attraction(), scope.session(),
                mode == Mode.VISIT ? from.toLocalDateTime() : FIRST_DATE,
                mode == Mode.VISIT ? midnight.toLocalDateTime() : AFTER_LAST_VISIT,
                mode == Mode.TRADE ? utc(from.toInstant()) : FIRST_DATE, utc(end));

        var totals = new Counts();
        var countsBySession = new HashMap<Long, Counts>();
        List<ReportReader.FactTotal> facts = reader.countFacts(window);
        long factTotal = 0;
        for (var fact : facts) {
            totals.add(fact);
            countsBySession.computeIfAbsent(fact.sessionId(), id -> new Counts()).add(fact);
            factTotal += fact.count();
        }
        if (mode != Mode.TRADE) {
            for (var state : reader.countStates(window, mode == Mode.VISIT)) {
                totals.add(state);
                countsBySession.computeIfAbsent(state.sessionId(), id -> new Counts()).add(state);
            }
        }
        var sessions = new ArrayList<Session>();
        if (mode != Mode.TRADE) {
            for (var row : reader.sessions(window, mode == Mode.AS_OF)) {
                var quotaStatus = row.capacity() != null ? QuotaStatus.KNOWN
                        : "CREATED".equals(row.openingKind()) ? QuotaStatus.NOT_CREATED : QuotaStatus.UNKNOWN;
                if (scope.session() == 0 && quotaStatus == QuotaStatus.NOT_CREATED) {
                    continue;
                }
                var counts = countsBySession.getOrDefault(row.id(), new Counts());
                boolean ended = mode == Mode.AS_OF && !now.isBefore(midnight.toInstant())
                        ? row.endsAt().isBefore(midnight.toLocalDateTime()) : !row.endsAt().isAfter(nowLocal);
                counts.expiredUnused = ended ? counts.unused() : 0;
                totals.expiredUnused += counts.expiredUnused;
                if (quotaStatus != QuotaStatus.NOT_CREATED) {
                    totals.addQuota(row);
                }
                counts.addQuota(row);
                sessions.add(new Session(row.code(), row.startsAt().atOffset(BEIJING),
                        row.endsAt().atOffset(BEIJING), quotaStatus, counts.summary(true)));
            }
        }
        Totals computed = new Totals(totals.summary(mode != Mode.TRADE), List.copyOf(sessions));
        List<Detail> details = mode == Mode.TRADE ? reader.tradeDetails(window, page)
                : reader.orderDetails(window, mode == Mode.VISIT, page);
        Optional<CloseRecord> saved = mode == Mode.AS_OF ? findClose(date, scope) : Optional.empty();
        Map<String, EventBounds> currentBounds = saved.isPresent() || confirmingAdmin != null
                ? reader.bounds(window) : Map.of();
        if (confirmingAdmin != null && saved.isEmpty()) {
            var snapshot = new Snapshot(now, "VERIFIED_NO_PENDING_WRITER", currentBounds);
            saveClose(date, scope, midnight.toInstant(), snapshot, confirmingAdmin, computed);
            saved = Optional.of(new CloseRecord(computed, snapshot));
        }
        var original = saved.orElse(null);
        boolean drift = original != null && (!original.totals().equals(computed)
                || !original.snapshot().eventBounds().equals(currentBounds));
        boolean hasData = factTotal > 0 || sessions.stream().anyMatch(s -> s.quotaStatus() != QuotaStatus.NOT_CREATED);
        return new Result(mode, date, scope.attractionCode(), scope.sessionCode(), mode == Mode.AS_OF ? null : from,
                mode == Mode.VISIT ? null : midnight, mode == Mode.AS_OF ? effective : now,
                mode != Mode.AS_OF ? null : original == null ? "PROVISIONAL" : "CONFIRMED",
                original == null ? null : original.totals(), drift, original == null ? null : original.snapshot(),
                computed.summary(), computed.sessions(), details, mode == Mode.TRADE ? factTotal : totals.orders, hasData);
    }

    private Scope scope(String attractionCode, String rawSession) {
        String sessionCode = rawSession == null || rawSession.isBlank() ? null : rawSession.trim();
        if (!VisitSessionCode.isValid(attractionCode) || (sessionCode != null && !VisitSessionCode.isValid(sessionCode))) {
            throw TicketingException.invalid("景点或场次编号格式无效");
        }
        long attraction = jdbc.sql("SELECT id FROM attractions WHERE code = :code").param("code", attractionCode)
                .query(Long.class).optional().orElseThrow(() -> TicketingException.notFound("景点不存在"));
        long session = sessionCode == null ? 0 : jdbc.sql("""
                SELECT id FROM visit_sessions WHERE attraction_id = :attraction AND code = :code
                """).param("attraction", attraction).param("code", sessionCode).query(Long.class).optional()
                .orElseThrow(() -> TicketingException.notFound("该景点下没有此场次"));
        return new Scope(attraction, session, attractionCode, sessionCode);
    }

    private Optional<CloseRecord> findClose(LocalDate date, Scope scope) {
        return jdbc.sql("""
                SELECT computed_at_utc, result_json, event_bounds_json FROM report_closes
                WHERE business_date = :date AND attraction_id = :attraction AND session_scope = :session
                """).param("date", date).param("attraction", scope.attraction()).param("session", scope.session())
                .query((rs, idx) -> {
                    try {
                        var at = rs.getObject("computed_at_utc", LocalDateTime.class).toInstant(ZoneOffset.UTC);
                        return new CloseRecord(json.readValue(rs.getString("result_json"), Totals.class),
                                new Snapshot(at, "VERIFIED_NO_PENDING_WRITER",
                                        json.readValue(rs.getString("event_bounds_json"), BOUNDS)));
                    } catch (JsonProcessingException error) {
                        throw new IllegalStateException("收盘快照无法读取", error);
                    }
                }).optional();
    }

    private void saveClose(LocalDate date, Scope scope, Instant cutoff, Snapshot snapshot, long adminId, Totals totals) {
        try {
            jdbc.sql("""
                    INSERT INTO report_closes (business_date, attraction_id, session_scope, cutoff_exclusive_utc,
                                               computed_at_utc, confirmed_by, result_json, event_bounds_json)
                    VALUES (:date, :attraction, :session, :cutoff, :computed, :admin, :result, :bounds)
                    """).param("date", date).param("attraction", scope.attraction()).param("session", scope.session())
                    .param("cutoff", utc(cutoff)).param("computed", utc(snapshot.computedAt())).param("admin", adminId)
                    .param("result", json.writeValueAsString(totals))
                    .param("bounds", json.writeValueAsString(snapshot.eventBounds())).update();
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("收盘快照无法写入", error);
        }
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static OffsetDateTime dayStart(LocalDate date) {
        return date.atStartOfDay().atOffset(BEIJING);
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private record Scope(long attraction, long session, String attractionCode, String sessionCode) { }
    private record CloseRecord(Totals totals, Snapshot snapshot) { }

    private static final class Counts {
        long orders, payments, paid, refunded, issued, voided, redeemed, expiredUnused;
        long capacity, reserved, sold;
        boolean hasQuota;
        boolean missingQuota;
        final Map<String, Long> states = new TreeMap<>();
        final Map<String, Long> sources = new TreeMap<>();

        void add(ReportReader.FactTotal row) {
            switch (row.kind()) {
                case "ORDER" -> orders += row.count();
                case "PAYMENT" -> { payments += row.count(); paid += row.amountFen(); }
                case "REFUND" -> { refunded += row.amountFen(); voided += row.ticketCount(); }
                case "ISSUED" -> issued += row.count();
                case "REDEEMED" -> redeemed += row.count();
                default -> { /* Other facts are exposed in transaction details and snapshot scope. */ }
            }
        }

        void add(ReportReader.StateTotal row) {
            states.merge(row.status(), row.count(), Long::sum);
            if (row.historySource() != null) {
                sources.merge(row.historySource(), row.count(), Long::sum);
            }
        }

        void addQuota(ReportReader.SessionRow row) {
            if (row.capacity() == null) {
                missingQuota = true;
                return;
            }
            hasQuota = true;
            capacity += row.capacity();
            reserved += row.reserved();
            sold += row.sold();
        }

        long unused() {
            return issued - voided - redeemed;
        }

        Summary summary(boolean inventory) {
            boolean quotaKnown = inventory && hasQuota && !missingQuota;
            return new Summary(orders, payments, paid, refunded, paid - refunded, issued, voided, redeemed,
                    inventory ? unused() : null, inventory ? expiredUnused : null, quotaKnown ? capacity : null,
                    quotaKnown ? capacity - reserved - sold : null, quotaKnown ? reserved : null, quotaKnown ? sold : null,
                    Map.copyOf(states), Map.copyOf(sources));
        }
    }
}
