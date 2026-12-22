package cn.edu.sunshine.ticketbooking.catalog;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class VisitSessionReader {

    private static final ZoneId TICKETING_ZONE = ZoneId.of("Asia/Shanghai");

    private final JdbcClient jdbc;

    private final Restrictions restrictions;

    VisitSessionReader(JdbcClient jdbc, Restrictions restrictions) {
        this.restrictions = restrictions;
        this.jdbc = jdbc;
    }

    Optional<VisitSession> findByCode(String code) {
        return jdbc.sql("""
                SELECT s.code, EXISTS(SELECT 1 FROM session_ticket_types t WHERE t.session_id=s.id
                    AND t.refund_policy_code IN ('FULL_REFUND_BEFORE_START','NO_REFUND')) AS offered, a.code AS attraction_code, a.name AS attraction_name,
                       s.starts_at, s.ends_at, s.sales_cutoff_at,
                       s.capacity, s.available_count, s.reserved_count, s.sold_count
                FROM visit_sessions s
                JOIN attractions a ON a.id = s.attraction_id
                WHERE s.code = :code
                """)
                .param("code", code)
                .query((row, index) -> new SessionRow(row.getString("code"), row.getString("attraction_code"),
                        row.getString("attraction_name"), readTicketingTime(row, "starts_at"),
                        readTicketingTime(row, "ends_at"), readTicketingTime(row, "sales_cutoff_at"),
                        readQuota(row), row.getBoolean("offered")))
                .optional()
                .map(this::mapSession);
    }

    private VisitSession mapSession(SessionRow row) {
        var window = restrictions.read(row.code(), row.startsAt(), row.endsAt());
        String reason = window.bookReason(row.salesCutoffAt(), row.quota().available(), row.offered());
        return new VisitSession(
                row.code(), row.attractionCode(), row.attractionName(), row.startsAt(), row.endsAt(),
                row.salesCutoffAt(), row.quota(), reason == null, reason,
                window.until(row.salesCutoffAt()), window.restrictions());
    }

    private record SessionRow(String code, String attractionCode, String attractionName,
                              OffsetDateTime startsAt, OffsetDateTime endsAt, OffsetDateTime salesCutoffAt,
                              VisitSession.Quota quota, boolean offered) {}

    static OffsetDateTime readTicketingTime(ResultSet row, String column) throws SQLException {
        return row.getObject(column, LocalDateTime.class).atZone(TICKETING_ZONE).toOffsetDateTime();
    }

    static VisitSession.Quota readQuota(ResultSet row) throws SQLException {
        return new VisitSession.Quota(row.getInt("capacity"), row.getInt("available_count"),
                row.getInt("reserved_count"), row.getInt("sold_count"));
    }
}
