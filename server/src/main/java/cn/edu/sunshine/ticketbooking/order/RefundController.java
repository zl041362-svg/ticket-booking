package cn.edu.sunshine.ticketbooking.order;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import cn.edu.sunshine.ticketbooking.auth.AccountService;
import cn.edu.sunshine.ticketbooking.auth.AccountService.Role;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import static cn.edu.sunshine.ticketbooking.api.TicketingInput.text;

/** M2.2 退票接口：游客申请/查询与管理员审核/任务队列。 */
@RestController
@RequestMapping("/api/v1")
public class RefundController {
    private final AccountService accounts;
    private final RefundApplicationService refunds;

    RefundController(AccountService accounts, RefundApplicationService refunds) {
        this.accounts = accounts;
        this.refunds = refunds;
    }

    @PostMapping("/orders/{orderNo}/refund-applications")
    public ResponseEntity<RefundViews.Application> apply(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @PathVariable String orderNo, @RequestBody JsonNode body) {
        long tourist = accounts.require(header, Role.TOURIST).id();
        var view = refunds.apply(tourist, orderNo, text(body, "requestId"), optionalText(body, "reason"));
        return ResponseEntity.status(view.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore()).body(view);
    }

    @GetMapping("/orders/{orderNo}/refund")
    public ResponseEntity<RefundViews.OrderRefund> touristView(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @PathVariable String orderNo) {
        long tourist = accounts.require(header, Role.TOURIST).id();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(refunds.touristView(tourist, orderNo));
    }

    @GetMapping("/refund-applications/by-request/{requestId}")
    public ResponseEntity<RefundViews.Application> byRequest(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @PathVariable String requestId) {
        long tourist = accounts.require(header, Role.TOURIST).id();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(refunds.byRequest(tourist, requestId));
    }

    @GetMapping("/admin/refund-applications")
    public ResponseEntity<RefundViews.ListPage> list(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String requestId,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false, defaultValue = "50") int limit,
            @RequestParam(required = false, defaultValue = "0") int offset) {
        AccountService.Principal admin = accounts.require(header, Role.ADMIN);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(refunds.list(admin, status, requestId, from, to, limit, offset));
    }

    @GetMapping("/admin/refund-applications/{refundNo}")
    public ResponseEntity<RefundViews.Detail> detail(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @PathVariable String refundNo) {
        accounts.require(header, Role.ADMIN);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(refunds.detail(refundNo));
    }

    @PostMapping("/admin/refund-applications/{refundNo}/approval")
    public ResponseEntity<RefundViews.Approval> approve(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @PathVariable String refundNo, @RequestBody JsonNode body) {
        AccountService.Principal admin = accounts.require(header, Role.ADMIN);
        var view = refunds.approve(admin, refundNo, text(body, "requestId"), optionalText(body, "reason"));
        return ResponseEntity.status(HttpStatus.ACCEPTED).cacheControl(CacheControl.noStore()).body(view);
    }

    @PostMapping("/admin/refund-applications/{refundNo}/rejection")
    public ResponseEntity<RefundViews.Rejection> reject(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @PathVariable String refundNo, @RequestBody JsonNode body) {
        AccountService.Principal admin = accounts.require(header, Role.ADMIN);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(refunds.reject(admin, refundNo, text(body, "requestId"), text(body, "reason")));
    }

    @GetMapping("/admin/refund-tasks")
    public ResponseEntity<RefundViews.TaskPage> tasks(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @RequestParam(required = false) String state,
            @RequestParam(required = false, defaultValue = "50") int limit,
            @RequestParam(required = false, defaultValue = "0") int offset) {
        accounts.require(header, Role.ADMIN);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(refunds.tasks(state, limit, offset));
    }

    private static String optionalText(JsonNode body, String field) {
        JsonNode value = body.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        if (!value.isTextual()) {
            throw TicketingException.invalid(field + "必须为字符串");
        }
        return value.textValue();
    }
}
