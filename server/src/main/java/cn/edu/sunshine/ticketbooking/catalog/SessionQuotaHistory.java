package cn.edu.sunshine.ticketbooking.catalog;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class SessionQuotaHistory {

    private final JdbcClient jdbc;

    SessionQuotaHistory(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<SessionQuota> findBefore(String sessionCode, Instant cutoffExclusive) {
        Instant cutoffAtMicrosecond = cutoffExclusive.truncatedTo(ChronoUnit.MICROS);
        if (!cutoffAtMicrosecond.equals(cutoffExclusive)) {
            cutoffAtMicrosecond = cutoffAtMicrosecond.plus(1, ChronoUnit.MICROS);
        }
        return jdbc.sql("""
                SELECT e.capacity, e.reserved_count, e.sold_count
                FROM session_quota_events e
                JOIN visit_sessions s ON s.id = e.session_id
                WHERE s.code = :code AND e.occurred_at_utc < :cutoff
                ORDER BY e.occurred_at_utc DESC, e.id DESC
                LIMIT 1
                """)
                .param("code", sessionCode)
                .param("cutoff", LocalDateTime.ofInstant(cutoffAtMicrosecond, ZoneOffset.UTC))
                .query(SessionQuota.class)
                .optional();
    }
}
