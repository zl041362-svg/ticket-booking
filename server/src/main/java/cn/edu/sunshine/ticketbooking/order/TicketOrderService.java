package cn.edu.sunshine.ticketbooking.order;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.UUID;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import cn.edu.sunshine.ticketbooking.catalog.SessionQuotaCommands;
import cn.edu.sunshine.ticketbooking.catalog.SessionQuotaCommands.BookingSlot;
import cn.edu.sunshine.ticketbooking.catalog.TicketTypeCatalog;
import cn.edu.sunshine.ticketbooking.catalog.TicketTypeCatalog.Selection;
import org.springframework.http.HttpStatus;
import cn.edu.sunshine.ticketbooking.report.ReportWriteGate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static cn.edu.sunshine.ticketbooking.order.TicketOrderRepository.TICKETING_ZONE;

@Service
class TicketOrderService {
    private static final Duration PAYMENT_WINDOW = Duration.ofMinutes(15);
    private static final long MAX_EXACT_CLIENT_AMOUNT = 9_007_199_254_740_991L;

    private final TicketOrderRepository orders;
    private final SessionQuotaCommands quota;
    private final TicketTypeCatalog ticketTypes;
    private final Clock clock;
    private final ReportWriteGate reportWriteGate;

    TicketOrderService(TicketOrderRepository orders, SessionQuotaCommands quota, TicketTypeCatalog ticketTypes, Clock clock, ReportWriteGate reportWriteGate) {
        this.orders = orders;
        this.quota = quota;
        this.ticketTypes = ticketTypes;
        this.clock = clock;
        this.reportWriteGate = reportWriteGate;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Created create(long accountId, OrderRequest request) {
        reportWriteGate.enterWriter();
        // A visitor's request IDs are shared across all sessions. Lock the visitor before locking any session.
        if (!orders.lockTourist(accountId)) {
            throw new TicketingException(HttpStatus.FORBIDDEN, "FORBIDDEN", "当前角色无法下单");
        }
        var prior = orders.findByRequest(accountId, request.requestId());
        if (prior.isPresent()) {
            TicketOrder saved = prior.get();
            if (!request.matches(saved)) {
                throw TicketingException.conflict("REQUEST_CONFLICT", "该请求标识已用于其他下单内容");
            }
            return new Created(saved, false);
        }

        BookingSlot slot = quota.lockBookingSlot(request.sessionCode())
                .orElseThrow(() -> TicketingException.notFound("场次不存在"));
        Selection selection = ticketTypes.lockSelection(slot.id(), request.ticketTypeCode());
        Instant time = clock.instant().truncatedTo(ChronoUnit.MICROS);
        OffsetDateTime cutoff = slot.salesCutoffAt().atZone(TICKETING_ZONE).toOffsetDateTime();
        if (!time.isBefore(cutoff.toInstant())) {
            throw TicketingException.conflict("SALES_CLOSED", "该场次已停售");
        }
        if (request.quantity() > slot.quota().available()) {
            throw TicketingException.conflict("QUOTA_INSUFFICIENT", "场次剩余票额不足");
        }
        long totalPriceFen = (long) selection.unitPriceFen() * request.quantity();
        if (totalPriceFen > MAX_EXACT_CLIENT_AMOUNT) {
            throw TicketingException.invalid("订单金额超过可处理范围，请减少购票数量");
        }

        OffsetDateTime createdAt = time.atZone(TICKETING_ZONE).toOffsetDateTime();
        OffsetDateTime deadline = createdAt.plus(PAYMENT_WINDOW);
        if (deadline.isAfter(cutoff)) {
            deadline = cutoff;
        }
        String number = "TB-" + UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
        TicketOrder order = new TicketOrder(number, request.requestId(), "PENDING_PAYMENT", request.sessionCode(),
                selection.attractionName(), selection.code(), selection.name(), request.quantity(), selection.unitPriceFen(),
                totalPriceFen, slot.startsAt().atZone(TICKETING_ZONE).toOffsetDateTime(),
                slot.endsAt().atZone(TICKETING_ZONE).toOffsetDateTime(), cutoff, selection.refundRule(), createdAt, deadline,
                null, null, RefundPolicyView.snapshot(selection.refundPolicyCode()), null,
                TicketOrder.useStateOf("PENDING_PAYMENT"));
        long id = orders.insert(accountId, slot.id(), order);
        orders.recordTransition(id, "ORDER_CREATED", null, "PENDING_PAYMENT",
                TicketOrderRepository.utcOf(time), "account:" + accountId, request.requestId(), null, null);
        quota.reserveForOrder(slot, id, accountId, request.quantity(), time);
        return new Created(order, true);
    }

    TicketOrder getByRequest(long accountId, String requestId) {
        return orders.findByRequest(accountId, OrderRequest.requireRequestId(requestId))
                .orElseThrow(() -> TicketingException.notFound("未找到该请求的订单"));
    }

    TicketOrder getForTourist(long accountId, String orderNo) {
        return orders.findForTourist(accountId, orderNo).orElseThrow(() -> TicketingException.notFound("订单不存在"));
    }

    TicketOrder getForAdmin(String orderNo) {
        return orders.findForAdmin(orderNo).orElseThrow(() -> TicketingException.notFound("订单不存在"));
    }

    record Created(TicketOrder order, boolean inserted) { }
}
