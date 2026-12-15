package cn.edu.sunshine.ticketbooking.order;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Locale;
import java.util.UUID;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import cn.edu.sunshine.ticketbooking.catalog.Restrictions;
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
    private final Restrictions restrictions;
    @org.springframework.beans.factory.annotation.Value("${ticketing.offer.required:false}")
    private boolean requireOffer;
    private final ReportWriteGate reportWriteGate;

    TicketOrderService(TicketOrderRepository orders, SessionQuotaCommands quota, TicketTypeCatalog ticketTypes, Restrictions restrictions, ReportWriteGate reportWriteGate) {
        this.orders = orders;
        this.quota = quota;
        this.ticketTypes = ticketTypes;
        this.restrictions = restrictions;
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

        if (requireOffer && request.expectedUnitPriceFen() == null) {
            throw new TicketingException(HttpStatus.BAD_REQUEST,"OFFER_REQUIRED","请更新客户端后重新选票");
        }
        BookingSlot slot = quota.lockBookingSlot(request.sessionCode())
                .orElseThrow(() -> TicketingException.notFound("场次不存在"));
        Selection selection = ticketTypes.lockSelection(slot.id(), request.ticketTypeCode());
        var window = restrictions.lock(slot.attractionId(), slot.startsAt(), slot.endsAt(), false);
        Instant time = window.now().toInstant();
        window.checkSale(false);
        OffsetDateTime cutoff = slot.salesCutoffAt().atZone(TICKETING_ZONE).toOffsetDateTime();
        if (!time.isBefore(cutoff.toInstant())) {
            throw TicketingException.conflict("SALES_CLOSED", "该场次已停售");
        }
        if (request.quantity() > slot.quota().available()) {
            throw TicketingException.conflict("QUOTA_INSUFFICIENT", "场次剩余票额不足");
        }
        if (RefundPolicy.LEGACY_UNSPECIFIED.equals(selection.refundPolicyCode())) {
            throw TicketingException.conflict("POLICY_UNCONFIRMED","该票种退票条件待管理员确认");
        }
        if (request.expectedUnitPriceFen()!=null && (request.expectedUnitPriceFen()!=selection.unitPriceFen()
                || !request.expectedPolicyCode().equals(selection.refundPolicyCode()))) {
            throw TicketingException.offerChanged(selection.unitPriceFen(),selection.refundPolicyCode(),selection.refundRule());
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
