package cn.edu.sunshine.ticketbooking.report;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import cn.edu.sunshine.ticketbooking.report.ReportViews.Detail;
import cn.edu.sunshine.ticketbooking.report.ReportViews.EventBounds;
import cn.edu.sunshine.ticketbooking.report.ReportViews.HistorySource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class ReportReader {
    static final int PAGE_SIZE = 25;
    static final ZoneOffset BEIJING = ZoneOffset.ofHours(8);
    static final LocalDateTime FIRST_DATE = LocalDateTime.of(1000, 1, 1, 0, 0);

    // Each axis shares the same session scope. Each money row comes from exactly one receipt.
    private static final String SCOPE = """
            WITH scope AS (
                SELECT id, code, starts_at, ends_at, capacity, reserved_count, sold_count
                FROM visit_sessions
                WHERE attraction_id = :attraction AND (:session = 0 OR id = :session)
                    AND starts_at >= :visitFrom AND starts_at < :visitTo
            ), orders_in_scope AS (
                SELECT o.*, s.code AS report_session_code
                FROM scope s JOIN ticket_orders o ON o.session_id = s.id
                WHERE o.created_at_utc < :toUtc
            )
            """;
    private static final String FACTS = SCOPE + """
            , all_facts AS (
                SELECT 'ORDER' AS kind, o.id AS event_id, o.session_id, o.order_no,
                       o.report_session_code AS session_code, o.order_no AS reference, o.created_at_utc AS event_at,
                       CAST(NULL AS SIGNED) AS amount_fen, CAST(NULL AS SIGNED) AS ticket_count,
                       CAST(NULL AS CHAR(32)) AS status
                FROM orders_in_scope o
                UNION ALL
                SELECT 'PAYMENT', p.id, o.session_id, o.order_no, o.report_session_code, p.payment_no,
                       p.paid_at_utc, p.amount_fen, NULL, NULL
                FROM orders_in_scope o JOIN mock_payments p ON p.order_id = o.id
                UNION ALL
                SELECT 'ISSUED', t.id, o.session_id, o.order_no, o.report_session_code, t.ticket_code,
                       t.issued_at_utc, NULL, 1, NULL
                FROM orders_in_scope o JOIN electronic_tickets t ON t.order_id = o.id
                UNION ALL
                SELECT 'REFUND', r.id, o.session_id, o.order_no, o.report_session_code, r.refund_no,
                       r.refunded_at_utc, r.amount_fen, r.ticket_count, NULL
                FROM orders_in_scope o JOIN refund_transactions r ON r.order_id = o.id
                UNION ALL
                SELECT 'REDEEMED', d.id, o.session_id, o.order_no, o.report_session_code, d.redemption_no,
                       d.redeemed_at_utc, NULL, 1, NULL
                FROM orders_in_scope o JOIN electronic_tickets t ON t.order_id = o.id
                JOIN ticket_redemptions d ON d.ticket_id = t.id
                UNION ALL
                SELECT 'ORDER_CLOSED', o.id, o.session_id, o.order_no, o.report_session_code, o.order_no,
                       o.closed_at_utc, NULL, NULL, o.close_reason
                FROM orders_in_scope o WHERE o.closed_at_utc IS NOT NULL
                UNION ALL
                SELECT 'ORDER_STATE', h.id, o.session_id, o.order_no, o.report_session_code, h.source_ref,
                       h.occurred_at_utc, NULL, NULL, h.to_status
                FROM orders_in_scope o JOIN order_state_transitions h ON h.order_id = o.id
                UNION ALL
                SELECT 'QUOTA', q.id, s.id, o.order_no, s.code, q.command_id, q.occurred_at_utc,
                       NULL, NULL, q.event_kind
                FROM scope s JOIN session_quota_events q ON q.session_id = s.id
                LEFT JOIN ticket_orders o ON o.id = q.order_id
            ), facts AS (
                SELECT * FROM all_facts WHERE event_at >= :fromUtc AND event_at < :toUtc
            )
            """;

    private static final String ORDER_STATES = SCOPE + """
            , state_evidence AS (
                SELECT o.id, o.session_id, o.order_no, o.report_session_code, o.created_at_utc,
                       o.status AS live_state, h.to_status AS logged_state,
                       CASE
                           WHEN o.closed_at_utc < :toUtc THEN 'CLOSED'
                           WHEN x.refunded_at_utc < :toUtc THEN 'REFUNDED'
                           WHEN p.id IS NULL OR p.paid_at_utc >= :toUtc THEN 'PENDING_PAYMENT'
                           WHEN r.id IS NULL THEN 'PAID'
                           WHEN r.reviewed_at_utc IS NULL OR r.reviewed_at_utc >= :toUtc THEN 'REFUND_REVIEWING'
                           WHEN r.status = 'REJECTED' THEN 'PAID'
                           WHEN r.status = 'FAILED' AND r.last_attempt_at_utc IS NULL THEN 'UNKNOWN'
                           WHEN r.status = 'FAILED' AND r.last_attempt_at_utc < :toUtc THEN 'PAID'
                           WHEN r.status = 'SUCCEEDED' AND x.id IS NULL THEN 'UNKNOWN'
                           ELSE 'REFUNDING'
                       END AS derived_state
                FROM orders_in_scope o
                LEFT JOIN mock_payments p ON p.order_id = o.id
                LEFT JOIN refund_transactions x ON x.order_id = o.id
                LEFT JOIN refund_requests r ON r.id = (
                    SELECT rr.id FROM refund_requests rr WHERE rr.order_id = o.id AND rr.applied_at_utc < :toUtc
                    ORDER BY rr.applied_at_utc DESC, rr.attempt_no DESC LIMIT 1
                )
                LEFT JOIN order_state_transitions h ON h.id = (
                    SELECT hh.id FROM order_state_transitions hh
                    WHERE hh.order_id = o.id AND hh.occurred_at_utc < :toUtc
                    ORDER BY hh.occurred_at_utc DESC, hh.seq_no DESC LIMIT 1
                )
            ), order_states AS (
                SELECT id, session_id, order_no, report_session_code, created_at_utc,
                       CASE WHEN :live THEN live_state ELSE COALESCE(logged_state, derived_state) END AS status,
                       CASE WHEN :live THEN NULL WHEN logged_state IS NOT NULL THEN 'TRANSITION_LOG'
                            WHEN derived_state = 'UNKNOWN' THEN 'UNKNOWN' ELSE 'DERIVED' END AS history_source,
                       CASE WHEN NOT :live AND logged_state IS NOT NULL AND derived_state <> 'UNKNOWN'
                                      AND logged_state <> derived_state THEN derived_state END AS conflicting_state
                FROM state_evidence
            )
            """;

    private final JdbcClient jdbc;

    ReportReader(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    List<SessionRow> sessions(Window window, boolean historical) {
        return bind(SCOPE + """
                SELECT s.id, s.code, s.starts_at, s.ends_at, opening.event_kind AS opening_kind,
                       CASE WHEN :historical THEN q.capacity ELSE s.capacity END AS capacity,
                       CASE WHEN :historical THEN q.reserved_count ELSE s.reserved_count END AS reserved,
                       CASE WHEN :historical THEN q.sold_count ELSE s.sold_count END AS sold
                FROM scope s
                LEFT JOIN session_quota_events opening ON opening.opening_session_id = s.id
                LEFT JOIN session_quota_events q ON :historical AND q.id = (
                    SELECT h.id FROM session_quota_events h WHERE h.session_id = s.id AND h.occurred_at_utc < :toUtc
                    ORDER BY h.occurred_at_utc DESC, h.id DESC LIMIT 1
                )
                ORDER BY s.starts_at, s.id
                """, window).param("historical", historical).query(SessionRow.class).list();
    }

    List<FactTotal> countFacts(Window window) {
        return bind(FACTS + """
                SELECT session_id, kind, COUNT(*) AS count,
                       COALESCE(SUM(amount_fen), 0) AS amount_fen, COALESCE(SUM(ticket_count), 0) AS ticket_count
                FROM facts GROUP BY session_id, kind
                """, window).query(FactTotal.class).list();
    }

    List<StateTotal> countStates(Window window, boolean live) {
        return bind(ORDER_STATES + """
                SELECT session_id, status, history_source, COUNT(*) AS count
                FROM order_states GROUP BY session_id, status, history_source
                """, window).param("live", live).query(StateTotal.class).list();
    }

    List<Detail> tradeDetails(Window window, int page) {
        return bind(FACTS + """
                SELECT kind, order_no, session_code, reference, event_at, amount_fen, ticket_count, status
                FROM facts ORDER BY event_at, kind, event_id LIMIT :limit OFFSET :offset
                """, window).param("limit", PAGE_SIZE).param("offset", offset(page))
                .query((rs, row) -> new Detail(rs.getString("kind"), rs.getString("order_no"),
                        rs.getString("session_code"), rs.getString("reference"), beijing(rs.getObject("event_at", LocalDateTime.class)),
                        rs.getObject("amount_fen", Long.class), rs.getObject("ticket_count", Long.class),
                        rs.getString("status"), null, null, false)).list();
    }

    List<Detail> orderDetails(Window window, boolean live, int page) {
        return bind(ORDER_STATES + """
                SELECT order_no, report_session_code, created_at_utc, status, history_source, conflicting_state
                FROM order_states ORDER BY created_at_utc, id LIMIT :limit OFFSET :offset
                """, window).param("live", live).param("limit", PAGE_SIZE).param("offset", offset(page))
                .query((rs, row) -> new Detail("ORDER", rs.getString("order_no"), rs.getString("report_session_code"),
                        rs.getString("order_no"), beijing(rs.getObject("created_at_utc", LocalDateTime.class)), null, null,
                        rs.getString("status"), source(rs.getString("history_source")),
                        rs.getString("conflicting_state"), rs.getString("conflicting_state") != null)).list();
    }

    Map<String, EventBounds> bounds(Window window) {
        var result = new LinkedHashMap<String, EventBounds>();
        bind(FACTS + """
                SELECT kind, MIN(event_id) AS min_id, MAX(event_id) AS max_id, COUNT(*) AS count
                FROM facts GROUP BY kind ORDER BY kind
                """, window).query((rs, row) -> Map.entry(rs.getString("kind"),
                new EventBounds(rs.getLong("min_id"), rs.getLong("max_id"), rs.getLong("count"))))
                .list().forEach(entry -> result.put(entry.getKey(), entry.getValue()));
        return result;
    }

    private JdbcClient.StatementSpec bind(String sql, Window window) {
        var spec = jdbc.sql(sql).param("attraction", window.attraction()).param("session", window.session())
                .param("visitFrom", window.visitFrom()).param("visitTo", window.visitTo()).param("toUtc", window.toUtc());
        return sql.contains(":fromUtc") ? spec.param("fromUtc", window.fromUtc()) : spec;
    }

    private static long offset(int page) {
        return (page - 1L) * PAGE_SIZE;
    }

    private static HistorySource source(String value) {
        return value == null ? null : HistorySource.valueOf(value);
    }

    private static OffsetDateTime beijing(LocalDateTime utc) {
        return utc.atOffset(ZoneOffset.UTC).withOffsetSameInstant(BEIJING);
    }

    record Window(long attraction, long session, LocalDateTime visitFrom, LocalDateTime visitTo,
                  LocalDateTime fromUtc, LocalDateTime toUtc) { }
    record SessionRow(long id, String code, LocalDateTime startsAt, LocalDateTime endsAt, String openingKind,
                      Long capacity, Long reserved, Long sold) { }
    record FactTotal(long sessionId, String kind, long count, long amountFen, long ticketCount) { }
    record StateTotal(long sessionId, String status, String historySource, long count) { }
}
