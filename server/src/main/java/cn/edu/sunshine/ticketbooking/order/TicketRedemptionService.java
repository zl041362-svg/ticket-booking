package cn.edu.sunshine.ticketbooking.order;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import cn.edu.sunshine.ticketbooking.catalog.Restrictions;
import cn.edu.sunshine.ticketbooking.auth.AccountService.Principal;
import cn.edu.sunshine.ticketbooking.auth.CheckerAccountService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import cn.edu.sunshine.ticketbooking.report.ReportWriteGate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.UUID;

import static cn.edu.sunshine.ticketbooking.order.TicketOrderRepository.TICKETING_ZONE;

@Service
class TicketRedemptionService {
    private final JdbcClient jdbc;
    private final TicketOrderRepository orders;
    private final CheckerAccountService checkers;
    private final Restrictions restrictions;
    private final ReportWriteGate reportWriteGate;

    TicketRedemptionService(JdbcClient jdbc, TicketOrderRepository orders, CheckerAccountService checkers, Restrictions restrictions, ReportWriteGate reportWriteGate) {
        this.jdbc = jdbc;
        this.orders = orders;
        this.checkers = checkers;
        this.restrictions = restrictions;
        this.reportWriteGate = reportWriteGate;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Preview preview(Principal checker, String rawCode) {
        Ticket ticket = findTicket(ticketCode(rawCode));
        requireGrant(checker, ticket.attractionId());
        var w = restrictions.inspectForPreview(ticket.attractionId(), ticket.startsAt(), ticket.endsAt());
        Denial denial = denial(ticket.orderStatus(), ticket.ticketStatus(), ticket.startsAt(), ticket.endsAt(), w);
        return new Preview(ticket.ticketCode(), ticket.orderNo(), ticket.attractionCode(), ticket.attractionName(),
                ticket.startsAt(), ticket.endsAt(), ticket.ticketStatus(), denial == null,
                denial == null ? null : denial.code(), denial == null ? null : denial.detail(),
                denial == null, denial == null ? null : denial.code(), boundary(w, ticket.startsAt(), ticket.endsAt()),
                ticket.ordinal(), ticket.ticketCount(),w.restrictions());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Receipt confirm(Principal checker, String rawCode, String rawRequest) {
        reportWriteGate.enterWriter();
        String code = ticketCode(rawCode);
        String request = requestId(rawRequest);
        // Grant replacement takes this same account lock. Refunds and redemptions share the order lock.
        if (jdbc.sql("SELECT id FROM accounts WHERE id = :id AND role = 'CHECKER' FOR UPDATE")
                .param("id", checker.id()).query(Long.class).optional().isEmpty()) {
            throw new TicketingException(HttpStatus.FORBIDDEN, "FORBIDDEN", "当前角色无权核销");
        }
        var previous = receipt(checker, request);
        if (previous != null) {
            if (!previous.ticketCode().equals(code)) {
                throw TicketingException.conflict("REQUEST_CONFLICT", "请求标识已用于另一张票");
            }
            return previous;
        }

        Ticket ticket = findTicket(code);
        requireGrant(checker, ticket.attractionId());
        var order = orders.lockById(ticket.orderId())
                .orElseThrow(() -> TicketingException.notFound("未找到电子票"));
        String status = jdbc.sql("SELECT status FROM electronic_tickets WHERE id = :id FOR UPDATE")
                .param("id", ticket.ticketId()).query(String.class).single();
        var w = restrictions.lock(ticket.attractionId(), ticket.startsAt().toLocalDateTime(), ticket.endsAt().toLocalDateTime(), false);
        Instant now = w.now().toInstant();
        Denial denial = denial(order.order().status(), status, order.order().startsAt(), order.order().endsAt(), w);
        if (denial != null) {
            throw TicketingException.conflict(denial.code(), denial.detail()).boundary(boundary(w, ticket.startsAt(), ticket.endsAt()));
        }

        int changed = jdbc.sql("UPDATE electronic_tickets SET status = 'USED' WHERE id = :id AND status = 'UNUSED'")
                .param("id", ticket.ticketId()).update();
        if (changed != 1) {
            throw new IllegalStateException("未能更新目标电子票");
        }
        int used = jdbc.sql("SELECT COUNT(*) FROM electronic_tickets WHERE order_id = :id AND status = 'USED'")
                .param("id", ticket.orderId()).query(Integer.class).single();
        int total = order.order().quantity();
        var utc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        String number = "RD-" + UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
        jdbc.sql("""
                INSERT INTO ticket_redemptions
                    (redemption_no, ticket_id, checker_account_id, attraction_id, request_id,
                     redeemed_at_utc, recorded_at_utc, used_count, ticket_count)
                VALUES (:number, :ticket, :checker, :attraction, :request, :time, UTC_TIMESTAMP(6), :used, :total)
                """).param("number", number).param("ticket", ticket.ticketId()).param("checker", checker.id())
                .param("attraction", ticket.attractionId()).param("request", request)
                .param("time", utc).param("used", used).param("total", total).update();
        jdbc.sql("""
                INSERT INTO electronic_ticket_events (ticket_id, event_kind, occurred_at_utc)
                VALUES (:ticket, 'REDEEMED', :time)
                """).param("ticket", ticket.ticketId()).param("time", utc).update();
        return new Receipt(number, request, code, ticket.orderNo(), ticket.attractionCode(), checker.username(),
                now.atZone(TICKETING_ZONE).toOffsetDateTime(), used, total, false);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Receipt byRequest(Principal checker, String rawRequest) {
        Receipt found = receipt(checker, requestId(rawRequest));
        if (found == null) {
            throw TicketingException.notFound("未查到该请求的成功核销记录");
        }
        return found;
    }

    private Receipt receipt(Principal checker, String request) {
        var row = jdbc.sql("""
                SELECT r.redemption_no, r.attraction_id, r.redeemed_at_utc, r.used_count, r.ticket_count,
                       t.ticket_code, o.order_no, a.code AS attraction_code
                FROM ticket_redemptions r
                JOIN electronic_tickets t ON t.id = r.ticket_id
                JOIN ticket_orders o ON o.id = t.order_id
                JOIN attractions a ON a.id = r.attraction_id
                WHERE r.checker_account_id = :checker AND r.request_id = :request
                """).param("checker", checker.id()).param("request", request)
                .query((rs, i) -> new StoredReceipt(rs.getLong("attraction_id"),
                        new Receipt(rs.getString("redemption_no"), request, rs.getString("ticket_code"),
                                rs.getString("order_no"), rs.getString("attraction_code"), checker.username(),
                                rs.getObject("redeemed_at_utc", LocalDateTime.class).atOffset(ZoneOffset.UTC)
                                        .atZoneSameInstant(TICKETING_ZONE).toOffsetDateTime(),
                                rs.getInt("used_count"), rs.getInt("ticket_count"), true)))
                .optional().orElse(null);
        if (row == null) return null;
        requireGrant(checker, row.attractionId());
        return row.receipt();
    }

    private Ticket findTicket(String code) {
        return jdbc.sql("""
                SELECT t.id AS ticket_id, t.ticket_code, t.status AS ticket_status, t.ordinal,
                       o.id AS order_id, o.order_no, o.status AS order_status, o.starts_at, o.ends_at, o.quantity,
                       a.id AS attraction_id, a.code AS attraction_code, o.attraction_name
                FROM electronic_tickets t
                JOIN ticket_orders o ON o.id = t.order_id
                JOIN visit_sessions s ON s.id = o.session_id
                JOIN attractions a ON a.id = s.attraction_id
                WHERE t.ticket_code = :code
                """).param("code", code)
                .query((rs, i) -> new Ticket(rs.getLong("ticket_id"), rs.getString("ticket_code"),
                        rs.getString("ticket_status"), rs.getLong("order_id"), rs.getString("order_no"),
                        rs.getString("order_status"), rs.getLong("attraction_id"), rs.getString("attraction_code"),
                        rs.getString("attraction_name"), rs.getObject("starts_at", LocalDateTime.class)
                                .atZone(TICKETING_ZONE).toOffsetDateTime(), rs.getObject("ends_at", LocalDateTime.class)
                                .atZone(TICKETING_ZONE).toOffsetDateTime(), rs.getInt("ordinal"), rs.getInt("quantity")))
                .optional().orElseThrow(() -> TicketingException.notFound("未找到电子票"));
    }

    private void requireGrant(Principal checker, long attractionId) {
        if (!checkers.hasGrant(checker.id(), attractionId)) {
            throw new TicketingException(HttpStatus.FORBIDDEN, "ATTRACTION_NOT_AUTHORIZED", "未获该景点授权");
        }
    }

    static OffsetDateTime boundary(Restrictions.Window w, OffsetDateTime start, OffsetDateTime end) {
        return w.until(w.now().isBefore(start) ? start : end);
    }

    static Denial denial(String order, String ticket, OffsetDateTime starts, OffsetDateTime ends, Restrictions.Window w) {
        Instant now = w.now().toInstant();
        if (order.equals("REFUND_REVIEWING") || order.equals("REFUNDING")) {
            return new Denial("REFUND_FROZEN", "退票办理中，暂不可核销");
        }
        if (order.equals("REFUNDED") || ticket.equals("VOID")) {
            return new Denial("TICKET_VOIDED", "电子票已作废");
        }
        if (ticket.equals("USED")) return new Denial("TICKET_ALREADY_USED", "电子票已核销");
        if (!order.equals("PAID") || !ticket.equals("UNUSED")) {
            return new Denial("ORDER_NOT_PAID", "订单或电子票当前不可核销");
        }
        if (w.closed()) return new Denial("TEMPORARY_CLOSURE", "闭园期间不能核销");
        if (now.isBefore(starts.toInstant())) return new Denial("SESSION_NOT_STARTED", "尚未到入园时段");
        if (!now.isBefore(ends.toInstant())) return new Denial("SESSION_ENDED", "入园时段已结束");
        return null;
    }

    private static String ticketCode(String raw) {
        String code = raw.strip().toUpperCase(Locale.ROOT);
        if (!code.matches("ET-[A-F0-9]{32}")) throw TicketingException.invalid("电子票码格式无效");
        return code;
    }

    private static String requestId(String raw) {
        if (!raw.matches("[A-Za-z0-9_-]{1,64}")) throw TicketingException.invalid("核销请求标识格式无效");
        return raw;
    }

    record Denial(String code, String detail) { }
    private record StoredReceipt(long attractionId, Receipt receipt) { }
    private record Ticket(long ticketId, String ticketCode, String ticketStatus, long orderId, String orderNo,
                          String orderStatus, long attractionId, String attractionCode, String attractionName,
                          OffsetDateTime startsAt, OffsetDateTime endsAt, int ordinal, int ticketCount) { }

    record Preview(String ticketCode, String orderNo, String attractionCode, String attractionName,
                   OffsetDateTime startsAt, OffsetDateTime endsAt, String ticketStatus,
                   boolean canConfirm, String code, String detail, boolean canRedeem,
                   String redeemReason, OffsetDateTime nextBoundaryAt, int ordinal, int ticketCount,
                   java.util.List<Restrictions.Interval> restrictions) { }
    record Receipt(String redemptionNo, String requestId, String ticketCode, String orderNo, String attractionCode,
                   String checkerUsername, OffsetDateTime redeemedAt, int usedCount, int ticketCount, boolean replayed) { }
}
