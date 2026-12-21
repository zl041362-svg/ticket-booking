package cn.edu.sunshine.ticketbooking.api;

import cn.edu.sunshine.ticketbooking.admin.AdminCheckerController;
import cn.edu.sunshine.ticketbooking.admin.OperationLogController;
import cn.edu.sunshine.ticketbooking.auth.AccountController;
import cn.edu.sunshine.ticketbooking.auth.CheckerController;
import cn.edu.sunshine.ticketbooking.catalog.AdminCatalogController;
import cn.edu.sunshine.ticketbooking.catalog.SessionBatchController;
import cn.edu.sunshine.ticketbooking.catalog.ClosureController;
import cn.edu.sunshine.ticketbooking.catalog.AttractionController;
import cn.edu.sunshine.ticketbooking.catalog.GalleryController;
import cn.edu.sunshine.ticketbooking.catalog.NearbyController;
import cn.edu.sunshine.ticketbooking.catalog.SessionQuotaCommands.AdjustmentConflict;
import cn.edu.sunshine.ticketbooking.catalog.SessionQuotaCommands.CapacityUnchanged;
import cn.edu.sunshine.ticketbooking.catalog.SessionQuotaCommands.ClockOutOfSync;
import cn.edu.sunshine.ticketbooking.catalog.SessionQuotaCommands.QuotaBelowCommitted;
import cn.edu.sunshine.ticketbooking.catalog.SessionQuotaCommands.SessionNotFound;
import cn.edu.sunshine.ticketbooking.order.RefundController;
import cn.edu.sunshine.ticketbooking.order.TicketOrderController;
import cn.edu.sunshine.ticketbooking.order.TicketRedemptionController;
import cn.edu.sunshine.ticketbooking.report.ReportController;
import cn.edu.sunshine.ticketbooking.message.VisitorMessageController;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice(assignableTypes = {AccountController.class, CheckerController.class,
        AttractionController.class, AdminCatalogController.class, SessionBatchController.class, AdminCheckerController.class,
        OperationLogController.class, TicketOrderController.class, RefundController.class, TicketRedemptionController.class,
        GalleryController.class, NearbyController.class, ReportController.class, VisitorMessageController.class, ClosureController.class})
class TicketingErrorAdvice {
    @ExceptionHandler(TicketingException.class)
    ResponseEntity<Problem> ticketing(TicketingException exception) {
        return ResponseEntity.status(exception.status()).cacheControl(CacheControl.noStore())
                .body(new Problem(exception.status().value(), exception.code(), exception.getMessage(),
                        exception.latestOffer(), exception.nextBoundaryAt(), exception.latestPreview()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Problem> unreadableInput() {
        return ticketing(TicketingException.invalid("请求体必须包含有效的 JSON 数据"));
    }

    @ExceptionHandler({MethodArgumentTypeMismatchException.class, MissingServletRequestParameterException.class})
    ResponseEntity<Problem> badParameter() {
        return ticketing(TicketingException.invalid("请求参数格式无效"));
    }

    @ExceptionHandler(ClockOutOfSync.class)
    ResponseEntity<Problem> clockOutOfSync(ClockOutOfSync exception) {
        return ticketing(new TicketingException(HttpStatus.SERVICE_UNAVAILABLE, "CLOCK_OUT_OF_SYNC", exception.getMessage()));
    }

    @ExceptionHandler(SessionNotFound.class)
    ResponseEntity<Problem> sessionNotFound(SessionNotFound exception) {
        return ticketing(TicketingException.notFound(exception.getMessage()));
    }

    @ExceptionHandler(QuotaBelowCommitted.class)
    ResponseEntity<Problem> quotaBelowCommitted(QuotaBelowCommitted exception) {
        return ticketing(TicketingException.conflict("QUOTA_BELOW_COMMITTED", exception.getMessage()));
    }

    @ExceptionHandler(CapacityUnchanged.class)
    ResponseEntity<Problem> capacityUnchanged(CapacityUnchanged exception) {
        return ticketing(TicketingException.conflict("QUOTA_UNCHANGED", exception.getMessage()));
    }

    @ExceptionHandler(AdjustmentConflict.class)
    ResponseEntity<Problem> adjustmentConflict(AdjustmentConflict exception) {
        return ticketing(TicketingException.conflict("REQUEST_CONFLICT", exception.getMessage()));
    }

    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    record Problem(int status, String code, String detail, Object latestOffer, java.time.OffsetDateTime nextBoundaryAt, Object latestPreview) { }
}
