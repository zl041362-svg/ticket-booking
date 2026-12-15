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
                .query((row, index) -> mapSession(row))
                .optional();
    }

    private VisitSession mapSession(ResultSet row) throws SQLException {
        var window = restrictions.read(row.getString("code"), readTicketingTime(row, "starts_at"),
                readTicketingTime(row, "ends_at"));
        var cutoff = readTicketingTime(row, "sales_cutoff_at");
        String reason = window.sale();
        if (!window.now().isBefore(cutoff)) reason = "SALES_CLOSED";
        else if (reason == null && row.getInt("available_count") == 0) reason = "QUOTA_INSUFFICIENT";
        else if (reason == null && !row.getBoolean("offered")) reason = "NO_TICKET_TYPE";
        return new VisitSession(
                row.getString("code"),
                row.getString("attraction_code"),
                row.getString("attraction_name"),
                readTicketingTime(row, "starts_at"),
                readTicketingTime(row, "ends_at"),
                readTicketingTime(row, "sales_cutoff_at"),
                readQuota(row), reason == null, reason, window.until(cutoff));
    }

    static OffsetDateTime readTicketingTime(ResultSet row, String column) throws SQLException {
        return row.getObject(column, LocalDateTime.class).atZone(TICKETING_ZONE).toOffsetDateTime();
    }

    static VisitSession.Quota readQuota(ResultSet row) throws SQLException {
        return new VisitSession.Quota(row.getInt("capacity"), row.getInt("available_count"),
                row.getInt("reserved_count"), row.getInt("sold_count"));
    }
}
