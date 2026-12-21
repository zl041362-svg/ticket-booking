package cn.edu.sunshine.ticketbooking.order;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.UUID;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import cn.edu.sunshine.ticketbooking.catalog.Restrictions;
import cn.edu.sunshine.ticketbooking.catalog.SessionQuotaCommands;
import org.springframework.http.HttpStatus;
import cn.edu.sunshine.ticketbooking.report.ReportWriteGate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
class MockPaymentService {
    private final TicketOrderRepository orders;
    private final MockPaymentRepository payments;
    private final SessionQuotaCommands quota;
    private final Restrictions restrictions;
    private final ReportWriteGate reportWriteGate;

    MockPaymentService(TicketOrderRepository orders, MockPaymentRepository payments,
                       SessionQuotaCommands quota, Restrictions restrictions, ReportWriteGate reportWriteGate) {
        this.orders = orders;
        this.payments = payments;
        this.quota = quota;
        this.restrictions = restrictions;
        this.reportWriteGate = reportWriteGate;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public OrderIssuance pay(long accountId, String orderNo, String requestId, long amountFen) {
        reportWriteGate.enterWriter();
        // Booking and payment take the account lock before any order or slot lock.
        if (!orders.lockTourist(accountId)) {
            throw new TicketingException(HttpStatus.FORBIDDEN, "FORBIDDEN", "仅游客可模拟支付");
        }
        var locked = orders.lockForTourist(accountId, orderNo)
                .orElseThrow(() -> TicketingException.notFound("订单不存在"));
        TicketOrder order = locked.order();

        var prior = payments.findByRequest(accountId, requestId);
        if (prior.isPresent()) {
            if (prior.get().orderId() != locked.id() || prior.get().amountFen() != amountFen) {
                throw TicketingException.conflict("REQUEST_CONFLICT", "支付请求标识已用于其他订单或金额");
            }
            return issuance(order);
        }
        if (order.status().equals("PAID")) {
            throw TicketingException.conflict("ORDER_ALREADY_PAID", "订单已支付，请查看电子票");
        }
        if (!order.status().equals("PENDING_PAYMENT")) {
            throw TicketingException.conflict("ORDER_NOT_PAYABLE", "订单当前状态不可支付");
        }
        if (amountFen != order.totalPriceFen()) {
            throw TicketingException.conflict("AMOUNT_MISMATCH", "支付金额与订单成交金额不一致");
        }

        var slot = quota.lockBookingSlot(locked.sessionId())
                .orElseThrow(() -> new IllegalStateException("待支付订单对应的场次不存在"));
        var w = restrictions.lock(slot.attractionId(), slot.startsAt(), slot.endsAt(), false);
        Instant now = w.now().toInstant();
        w.checkSale(true);
        if (!now.isBefore(order.payDeadlineAt().toInstant())) {
            throw TicketingException.conflict("PAYMENT_EXPIRED", "支付时间已到");
        }
        LocalDateTime paidAt = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        payments.insertPayment(locked.id(), accountId, requestId, newCode("PY"), amountFen, paidAt);
        for (int index = 0; index < order.quantity(); index++) {
            payments.insertTicket(locked.id(), index + 1, newCode("ET"), paidAt);
        }
        payments.recordIssuance(locked.id(), order.quantity());
        orders.markPaid(locked.id());
        orders.recordTransition(locked.id(), "PAYMENT_SUCCEEDED", "PENDING_PAYMENT", "PAID",
                paidAt, "account:" + accountId, requestId, null, null);
        quota.sellReservedForOrder(slot, locked.id(), accountId, order.quantity(), now);
        return issuance(orders.findForTourist(accountId, orderNo).orElseThrow());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public OrderIssuance getForTourist(long accountId, String orderNo) {
        return issuance(orders.findForTourist(accountId, orderNo)
                .orElseThrow(() -> TicketingException.notFound("订单不存在")));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public OrderIssuance getForAdmin(String orderNo) {
        return issuance(orders.findForAdmin(orderNo)
                .orElseThrow(() -> TicketingException.notFound("订单不存在")));
    }

    private OrderIssuance issuance(TicketOrder order) {
        var payment = payments.paymentForOrder(order.orderNo()).orElse(null);
        var w = restrictions.read(order.sessionCode(), order.startsAt(), order.endsAt());
        var tickets = payments.ticketsForOrder(order).stream().map(t -> {
            var denied = TicketRedemptionService.denial(order.status(), t.status(), t.startsAt(), t.endsAt(), w);
            String reason = denied == null ? null : denied.code();
            return new OrderIssuance.Ticket(t.ticketCode(), t.status(), t.attractionName(), t.startsAt(), t.endsAt(),
                    t.ordinal(), denied == null || "SESSION_NOT_STARTED".equals(reason), denied == null, reason,
                    TicketRedemptionService.boundary(w, t.startsAt(), t.endsAt()), w.closureStartsAt(), w.closureEndsAt(),w.restrictions());
        }).toList();
        return new OrderIssuance(order.orderNo(), payment, tickets, tickets.size());
    }

    private static String newCode(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
    }
}
