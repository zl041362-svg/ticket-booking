package cn.edu.sunshine.ticketbooking.order;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import cn.edu.sunshine.ticketbooking.catalog.SessionQuotaCommands;
import org.springframework.http.HttpStatus;
import cn.edu.sunshine.ticketbooking.report.ReportWriteGate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
class OrderCloseService {
    private final TicketOrderRepository orders;
    private final SessionQuotaCommands quota;
    private final Clock clock;
    private final ReportWriteGate reportWriteGate;

    OrderCloseService(TicketOrderRepository orders, SessionQuotaCommands quota, Clock clock, ReportWriteGate reportWriteGate) {
        this.orders = orders;
        this.quota = quota;
        this.clock = clock;
        this.reportWriteGate = reportWriteGate;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TicketOrder cancel(long accountId, String orderNo, String requestId) {
        reportWriteGate.enterWriter();
        if (!orders.lockTourist(accountId)) {
            throw new TicketingException(HttpStatus.FORBIDDEN, "FORBIDDEN", "仅游客可取消订单");
        }
        var locked = orders.lockForTourist(accountId, orderNo)
                .orElseThrow(() -> TicketingException.notFound("订单不存在"));
        if (locked.order().status().equals("CLOSED")) {
            return locked.order();
        }
        if (locked.order().status().equals("PAID")) {
            throw TicketingException.conflict("ORDER_ALREADY_PAID", "已支付订单不能按待支付订单取消");
        }
        if (!locked.order().status().equals("PENDING_PAYMENT")) {
            // 退票审核中/退款中/已退款的订单停留原状态，取消入口只返回业务拒绝，不进入关单事务。
            throw TicketingException.conflict("ORDER_NOT_PAYABLE", "订单当前状态不可取消");
        }
        if (orders.otherCloseRequest(accountId, requestId).isPresent()) {
            throw TicketingException.conflict("REQUEST_CONFLICT", "取消请求标识已用于其他订单");
        }
        return close(locked, accountId, requestId, false);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean expire(long orderId) {
        reportWriteGate.enterWriter();
        // A candidate may have paid or closed while this scan waited. The lock order
        // remains account, order, session for booking, payment and both close paths.
        var owner = orders.ownerId(orderId);
        if (owner.isEmpty() || !orders.lockTourist(owner.get())) {
            return false;
        }
        var locked = orders.lockById(orderId);
        if (locked.isEmpty() || !locked.get().order().status().equals("PENDING_PAYMENT")) {
            return false;
        }
        if (clock.instant().isBefore(locked.get().order().payDeadlineAt().toInstant())) {
            return false;
        }
        close(locked.get(), owner.get(), null, true);
        return true;
    }

    private TicketOrder close(TicketOrderRepository.LockedOrder locked, long accountId,
                              String requestId, boolean timeoutOnly) {
        var slot = quota.lockBookingSlot(locked.sessionId())
                .orElseThrow(() -> new IllegalStateException("待支付订单对应的场次不存在"));
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        boolean expired = !now.isBefore(locked.order().payDeadlineAt().toInstant());
        if (timeoutOnly && !expired) {
            return locked.order();
        }
        String reason = expired ? "PAYMENT_TIMEOUT" : "CANCELLED_BY_TOURIST";
        String savedRequest = expired ? null : requestId;
        LocalDateTime closedAt = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        orders.markClosed(locked.id(), reason, closedAt, savedRequest);
        // 事件种类跟着"实际是否到期"走：取消入口在已过支付截止时会落成超时关单，
        // 与 mock_payments / 票额事件的口径保持一致。
        orders.recordTransition(locked.id(), expired ? "ORDER_TIMEOUT_CLOSED" : "ORDER_CANCELLED",
                "PENDING_PAYMENT", "CLOSED", closedAt,
                expired ? TicketOrderRepository.ACTOR_CLOSE_SCAN : "account:" + accountId,
                savedRequest, null, reason);
        quota.releaseReservedForOrder(slot, locked.id(), accountId, locked.order().quantity(), now, reason);
        return orders.findForTourist(accountId, locked.order().orderNo()).orElseThrow();
    }

    java.util.List<Long> dueCandidates(int limit) {
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        return orders.expiredCandidateIds(now, limit);
    }
}
