package cn.edu.sunshine.ticketbooking.catalog;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class Restrictions {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final JdbcClient jdbc;
    private final Clock clock;

    Restrictions(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public record Window(OffsetDateTime now, String sale, boolean closed, OffsetDateTime next,
                         OffsetDateTime closureStartsAt, OffsetDateTime closureEndsAt, List<Interval> restrictions) {
        String bookReason(OffsetDateTime cutoff, int available, boolean offered) {
            if (!now.isBefore(cutoff)) return "SALES_CLOSED";
            if (sale != null) return sale;
            if (available == 0) return "QUOTA_INSUFFICIENT";
            return offered ? null : "NO_TICKET_TYPE";
        }

        public OffsetDateTime until(OffsetDateTime limit) {
            return limit.isAfter(now) && (next == null || limit.isBefore(next)) ? limit : next;
        }
        public void checkSale(boolean payment) {
            if ("TEMPORARY_CLOSURE".equals(sale)) {
                throw TicketingException.conflict(sale, "场次受临时闭园影响，暂不可交易").boundary(next);
            }
            if (!payment && sale != null) {
                throw TicketingException.conflict(sale, "场次暂停销售").boundary(next);
            }
        }
    }

    public Window read(String session, OffsetDateTime start, OffsetDateTime end) {
        long id = jdbc.sql("SELECT attraction_id FROM visit_sessions WHERE code = ?")
                .param(session).query(Long.class).single();
        return inspect(id, start.toLocalDateTime(), end.toLocalDateTime(), false);
    }

    public Window inspectForPreview(long id, OffsetDateTime start, OffsetDateTime end) {
        return inspect(id, start.toLocalDateTime(), end.toLocalDateTime(), false);
    }

    public Window lock(long id, LocalDateTime start, LocalDateTime end, boolean scheduling) {
        jdbc.sql("SELECT version FROM attraction_controls WHERE attraction_id = ?" +
                (scheduling ? " FOR UPDATE" : " FOR SHARE")).param(id).query(Long.class).single();
        return inspect(id, start, end, true);
    }

    private Window inspect(long id, LocalDateTime start, LocalDateTime end, boolean locking) {
        // Take time after waiting for the control row. Current reads also work under REPEATABLE_READ.
        var now = now();
        var utc = now.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
        var rows = jdbc.sql("""
                SELECT kind, starts_at, ends_at, reason, notice FROM attraction_closures
                WHERE attraction_id = ? AND starts_at < ? AND ends_at > ? AND ends_at > ?
                  AND published_at_utc <= ? AND (reopened_at_utc IS NULL OR reopened_at_utc > ?)
                ORDER BY starts_at, ends_at
                """ + (locking ? " FOR SHARE" : ""))
                .params(id, end, start, now.toLocalDateTime(), utc, utc)
                .query((rs, i) -> interval(rs)).list();
        return evaluate(now, rows);
    }

    public List<Interval> forAttraction(String code) {
        var now=now();
        var utc=now.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
        return jdbc.sql("""
                SELECT c.kind,c.starts_at,c.ends_at,c.reason,c.notice FROM attraction_closures c
                JOIN attractions a ON a.id=c.attraction_id
                WHERE a.code=? AND c.ends_at>? AND c.published_at_utc<=?
                AND (c.reopened_at_utc IS NULL OR c.reopened_at_utc>?) ORDER BY c.starts_at,c.ends_at,c.id
                """).params(code,now.toLocalDateTime(),utc,utc).query((rs,i)->interval(rs)).list();
    }

    OffsetDateTime now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS).atZone(ZONE).toOffsetDateTime();
    }

    // Only published, unreopened and intersecting intervals, ordered by start then end.
    static Window evaluate(OffsetDateTime now, List<Interval> rows) {
        String sale = null;
        OffsetDateTime next = null, from = null, to = null;
        for (var row : rows) {
            if ("TEMPORARY_CLOSURE".equals(row.kind())) {
                sale = row.kind();
                if (from == null) {
                    from = row.start();
                    to = row.end();
                } else if (!row.start().isAfter(to) && row.end().isAfter(to)) {
                    to = row.end();
                }
            } else if (sale == null) {
                sale = "SALES_PAUSED";
            }
            var change = row.start().isAfter(now) ? row.start() : row.end();
            if (next == null || change.isBefore(next)) next = change;
        }
        return new Window(now, sale, from != null && !from.isAfter(now), next, from, to,List.copyOf(rows));
    }

    static Interval interval(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Interval(rs.getString("kind"),VisitSessionReader.readTicketingTime(rs,"starts_at"),
                VisitSessionReader.readTicketingTime(rs,"ends_at"),rs.getString("reason"),rs.getString("notice"));
    }
    public record Interval(String kind, OffsetDateTime start, OffsetDateTime end, String reason, String notice) { }
}
