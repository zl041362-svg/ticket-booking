package cn.edu.sunshine.ticketbooking.order;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import cn.edu.sunshine.ticketbooking.catalog.SessionQuotaCommands;
import org.springframework.jdbc.core.simple.JdbcClient;
import cn.edu.sunshine.ticketbooking.report.ReportWriteGate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 退款阶段二：唯一的执行路径，由 {@link RefundRecoveryScanner} 逐笔以独立事务调用。
 * 成功时同一事务内作废全部票、回补已售一次、写退款流水并把订单置 REFUNDED。
 */
@Service
class RefundExecutionService {
    private static final String REFUND_REASON = "整单退款回补";
    private static final String CHANNEL_FAILURE = "REFUND_FAILED";

    private final JdbcClient jdbc;
    private final TicketOrderRepository orders;
    private final SessionQuotaCommands quota;
    private final RefundInjection injection;
    private final Clock clock;
    private final ReportWriteGate reportWriteGate;

    RefundExecutionService(JdbcClient jdbc, TicketOrderRepository orders, SessionQuotaCommands quota,
                           RefundInjection injection, Clock clock, ReportWriteGate reportWriteGate) {
        this.jdbc = jdbc;
        this.orders = orders;
        this.quota = quota;
        this.injection = injection;
        this.clock = clock;
        this.reportWriteGate = reportWriteGate;
    }

    List<Long> dueApplicationIds(int limit) {
        return jdbc.sql("""
                SELECT r.id FROM refund_requests r
                JOIN ticket_orders o ON o.id = r.order_id
                WHERE r.status = 'APPROVED' AND o.status = 'REFUNDING'
                ORDER BY r.id LIMIT :limit
                """).param("limit", limit).query(Long.class).list();
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public void execute(long applicationId) {
        reportWriteGate.enterWriter();
        TicketOrderRepository.LockedOrder locked = lockRefundingOrder(applicationId);
        if (locked == null) {
            return;
        }
        ExecutionRow application = findApproved(applicationId);
        if (application == null) {
            return;
        }
        if (refundExists(application.orderId())) {
            return;
        }
        TicketOrder order = locked.order();
        injection.beforeExecution(application.refundNo());

        List<Long> ticketIds = jdbc.sql("""
                SELECT id FROM electronic_tickets WHERE order_id = :orderId ORDER BY id FOR UPDATE
                """).param("orderId", application.orderId()).query(Long.class).list();
        if (ticketIds.size() != order.quantity()) {
            throw new IllegalStateException("电子票数量与订单不一致");
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        LocalDateTime nowUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        int voided = 0;
        for (long ticketId : ticketIds) {
            int updated = jdbc.sql("""
                    UPDATE electronic_tickets SET status = 'VOID' WHERE id = :id AND status = 'UNUSED'
                    """).param("id", ticketId).update();
            if (updated != 1) {
                throw new IllegalStateException("电子票状态已改变");
            }
            jdbc.sql("""
                    INSERT INTO electronic_ticket_events (ticket_id, event_kind, occurred_at_utc)
                    VALUES (:id, 'VOIDED', :at)
                    """).param("id", ticketId).param("at", nowUtc).update();
            voided++;
        }
        if (voided != order.quantity()) {
            throw new IllegalStateException("作废票数异常");
        }
        injection.afterTickets(application.refundNo());

        SessionQuotaCommands.BookingSlot slot = quota.lockBookingSlot(locked.sessionId())
                .orElseThrow(() -> new IllegalStateException("退款订单对应的场次不存在"));
        quota.refundSoldForOrder(slot, locked.id(), application.accountId(), order.quantity(), now, REFUND_REASON);
        injection.afterQuota(application.refundNo());

        String refundNo = "RF-" + UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
        jdbc.sql("""
                INSERT INTO refund_transactions (
                    refund_no, order_id, refund_request_id, amount_fen, ticket_count, refunded_at_utc,
                    operator_account_id, operator_username, request_id
                ) VALUES (
                    :refundNo, :orderId, :requestId, :amount, :tickets, :refundedAt,
                    :operatorId, :operatorName, :approveRequest
                )
                """)
                .param("refundNo", refundNo)
                .param("orderId", application.orderId())
                .param("requestId", application.id())
                .param("amount", order.totalPriceFen())
                .param("tickets", order.quantity())
                .param("refundedAt", nowUtc)
                .param("operatorId", application.reviewedByAccountId())
                .param("operatorName", application.reviewerUsername())
                .param("approveRequest", application.reviewRequestId())
                .update();
        jdbc.sql("""
                UPDATE refund_requests
                SET status = 'SUCCEEDED', processing_state = 'SETTLED', attempt_count = attempt_count + 1,
                    last_attempt_at_utc = :now, last_error_code = NULL
                WHERE id = :id AND status = 'APPROVED'
                """).param("now", nowUtc).param("id", applicationId).update();
        orders.markRefunded(locked.id(), nowUtc);
        // 执行路径唯一入口是退款恢复扫描（管理员批准只返回 202），所以操作人记为系统扫描。
        // source_ref 用退票申请号（RA-…）：成功、失败两条路径都有它；退款流水号（RF-…）
        // 可经 refund_requests.refund_no → refund_transactions.refund_request_id 反查。
        orders.recordTransition(locked.id(), "REFUND_SUCCEEDED", "REFUNDING", "REFUNDED", nowUtc,
                TicketOrderRepository.ACTOR_REFUND_SCAN, null, application.refundNo(), null);
    }

    /** 渠道模拟失败的终态补偿：申请 FAILED 与订单回 PAID 在同一事务提交。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public void compensate(long applicationId) {
        reportWriteGate.enterWriter();
        TicketOrderRepository.LockedOrder locked = lockRefundingOrder(applicationId);
        ExecutionRow application = findApproved(applicationId);
        if (locked == null || application == null) {
            return;
        }
        LocalDateTime nowUtc = LocalDateTime.ofInstant(
                clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
        jdbc.sql("""
                UPDATE refund_requests
                SET status = 'FAILED', processing_state = 'FAILED', attempt_count = attempt_count + 1,
                    last_attempt_at_utc = :now, last_error_code = :code
                WHERE id = :id AND status = 'APPROVED'
                """).param("now", nowUtc).param("code", CHANNEL_FAILURE).param("id", applicationId).update();
        orders.markPaidFromRefund(locked.id());
        orders.recordTransition(locked.id(), "REFUND_FAILED_RESTORED", "REFUNDING", "PAID", nowUtc,
                TicketOrderRepository.ACTOR_REFUND_SCAN, null, application.refundNo(), CHANNEL_FAILURE);
    }

    private TicketOrderRepository.LockedOrder lockRefundingOrder(long applicationId) {
        // The application always belongs to the same order. Resolve that ID without
        // taking an application lock, then serialize with review and ticket use on the order.
        return jdbc.sql("SELECT order_id FROM refund_requests WHERE id = :id")
                .param("id", applicationId).query(Long.class).optional()
                .flatMap(orders::lockById)
                .filter(locked -> "REFUNDING".equals(locked.order().status()))
                .orElse(null);
    }

    private ExecutionRow findApproved(long applicationId) {
        return jdbc.sql("""
                SELECT r.id, r.refund_no, r.order_id, r.account_id, r.reviewed_by_account_id,
                       r.review_request_id, rv.username AS reviewer_username
                FROM refund_requests r
                JOIN accounts rv ON rv.id = r.reviewed_by_account_id
                WHERE r.id = :id AND r.status = 'APPROVED'
                """).param("id", applicationId)
                .query((row, index) -> new ExecutionRow(row.getLong("id"), row.getString("refund_no"),
                        row.getLong("order_id"), row.getLong("account_id"),
                        row.getLong("reviewed_by_account_id"), row.getString("review_request_id"),
                        row.getString("reviewer_username")))
                .optional().orElse(null);
    }

    private boolean refundExists(long orderId) {
        return jdbc.sql("SELECT 1 FROM refund_transactions WHERE order_id = :orderId")
                .param("orderId", orderId).query(Integer.class).optional().isPresent();
    }

    record ExecutionRow(long id, String refundNo, long orderId, long accountId,
                        long reviewedByAccountId, String reviewRequestId, String reviewerUsername) { }
}
