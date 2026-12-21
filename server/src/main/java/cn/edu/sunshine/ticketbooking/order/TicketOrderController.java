package cn.edu.sunshine.ticketbooking.order;

import cn.edu.sunshine.ticketbooking.auth.AccountService;
import cn.edu.sunshine.ticketbooking.auth.AccountService.Role;
import cn.edu.sunshine.ticketbooking.api.TicketingException;
import cn.edu.sunshine.ticketbooking.catalog.TicketTypeCatalog;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class TicketOrderController {
    private final TicketOrderService orders;
    private final AccountService accounts;
    private final TicketTypeCatalog ticketTypes;
    private final MockPaymentService payments;
    private final OrderCloseService closes;
    private final TouristOrders history;
    private final cn.edu.sunshine.ticketbooking.catalog.Restrictions restrictions;

    record Detail(@com.fasterxml.jackson.annotation.JsonUnwrapped TicketOrder order, boolean canPay,
                  String payReason, java.time.OffsetDateTime nextBoundaryAt,
                  java.util.List<cn.edu.sunshine.ticketbooking.catalog.Restrictions.Interval> restrictions) { }

    private Detail detail(TicketOrder order) {
        var w = restrictions.read(order.sessionCode(), order.startsAt(), order.endsAt());
        if (!"PENDING_PAYMENT".equals(order.status())) return new Detail(order, false, "ORDER_NOT_PENDING", w.next(),w.restrictions());
        if (!w.now().isBefore(order.payDeadlineAt())) return new Detail(order, false, "PAYMENT_EXPIRED", null,w.restrictions());
        boolean blocked = "TEMPORARY_CLOSURE".equals(w.sale());
        return new Detail(order, !blocked, blocked ? w.sale() : null, w.until(order.payDeadlineAt()),w.restrictions());
    }

    TicketOrderController(TicketOrderService orders, AccountService accounts, TicketTypeCatalog ticketTypes,
                          MockPaymentService payments, OrderCloseService closes, TouristOrders history,
                          cn.edu.sunshine.ticketbooking.catalog.Restrictions restrictions) {
        this.restrictions = restrictions;
        this.history = history;
        this.orders = orders;
        this.accounts = accounts;
        this.ticketTypes = ticketTypes;
        this.payments = payments;
        this.closes = closes;
    }

    @GetMapping("/sessions/{sessionCode}/ticket-types")
    public ResponseEntity<TicketTypeCatalog.Options> ticketTypes(@PathVariable String sessionCode) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ticketTypes.options(sessionCode));
    }

    @GetMapping("/orders")
    public ResponseEntity<TouristOrders.Page> list(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @org.springframework.web.bind.annotation.RequestParam java.util.Map<String,String> params) {
        long account = accounts.require(header, Role.TOURIST).id();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(history.list(account, params));
    }

    @PostMapping("/orders")
    public ResponseEntity<Detail> create(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @RequestBody JsonNode body) {
        long tourist = accounts.require(header, Role.TOURIST).id();
        var created = orders.create(tourist, OrderRequest.parse(body));
        HttpStatus status = created.inserted() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(detail(created.order()));
    }

    @GetMapping("/orders/{orderNo}")
    public ResponseEntity<Detail> forTourist(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @PathVariable String orderNo) {
        long tourist = accounts.require(header, Role.TOURIST).id();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(detail(orders.getForTourist(tourist, orderNo)));
    }

    @GetMapping("/orders/by-request/{requestId}")
    public ResponseEntity<Detail> byRequest(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @PathVariable String requestId) {
        long tourist = accounts.require(header, Role.TOURIST).id();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(detail(orders.getByRequest(tourist, requestId)));
    }

    @GetMapping("/admin/orders/{orderNo}")
    public ResponseEntity<TicketOrder> forAdmin(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @PathVariable String orderNo) {
        accounts.require(header, Role.ADMIN);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(orders.getForAdmin(orderNo));
    }

    @PostMapping("/orders/{orderNo}/mock-payment")
    public ResponseEntity<OrderIssuance> pay(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @PathVariable String orderNo, @RequestBody JsonNode body) {
        long tourist = accounts.require(header, Role.TOURIST).id();
        JsonNode request = body.path("requestId");
        if (!request.isTextual() || !request.textValue().matches("[A-Za-z0-9_-]{1,64}")) {
            throw TicketingException.invalid("支付请求标识格式无效");
        }
        JsonNode amount = body.path("amountFen");
        if (!amount.isIntegralNumber() || !amount.canConvertToLong()
                || amount.longValue() < 0 || amount.longValue() > 9_007_199_254_740_991L) {
            throw TicketingException.invalid("支付金额必须为非负整数分");
        }
        return noStore(payments.pay(tourist, orderNo, request.textValue(), amount.longValue()));
    }

    @PostMapping("/orders/{orderNo}/cancel")
    public ResponseEntity<Detail> cancel(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @PathVariable String orderNo, @RequestBody JsonNode body) {
        long tourist = accounts.require(header, Role.TOURIST).id();
        JsonNode request = body.path("requestId");
        if (!request.isTextual() || !request.textValue().matches("[A-Za-z0-9_-]{1,64}")) {
            throw TicketingException.invalid("取消请求标识格式无效");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(detail(closes.cancel(tourist, orderNo, request.textValue())));
    }

    @GetMapping("/orders/{orderNo}/issuance")
    public ResponseEntity<OrderIssuance> touristIssuance(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @PathVariable String orderNo) {
        long tourist = accounts.require(header, Role.TOURIST).id();
        return noStore(payments.getForTourist(tourist, orderNo));
    }

    @GetMapping("/admin/orders/{orderNo}/issuance")
    public ResponseEntity<OrderIssuance> adminIssuance(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @PathVariable String orderNo) {
        accounts.require(header, Role.ADMIN);
        return noStore(payments.getForAdmin(orderNo));
    }

    private static ResponseEntity<OrderIssuance> noStore(OrderIssuance issuance) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(issuance);
    }
}
