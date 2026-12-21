package cn.edu.sunshine.ticketbooking.api;

import org.springframework.http.HttpStatus;

public class TicketingException extends RuntimeException {
    private final HttpStatus status;
    private final String code;
    private Object latestOffer;
    private Object latestPreview;
    private java.time.OffsetDateTime nextBoundaryAt;

    public Object latestOffer() { return latestOffer; }
    public Object latestPreview() { return latestPreview; }
    public TicketingException preview(Object preview) {
        latestPreview = preview;
        return this;
    }
    public java.time.OffsetDateTime nextBoundaryAt() { return nextBoundaryAt; }
    public TicketingException boundary(java.time.OffsetDateTime next) {
        nextBoundaryAt = next;
        return this;
    }
    public static TicketingException offerChanged(int price, String policy, String rule) {
        var failure = conflict("OFFER_CHANGED","票价或退票条件已变化，请重新确认");
        failure.latestOffer = java.util.Map.of("unitPriceFen",price,"refundPolicyCode",policy,"refundRule",rule);
        return failure;
    }

    public TicketingException(HttpStatus status, String code, String detail) {
        super(detail);
        this.status = status;
        this.code = code;
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }

    public static TicketingException invalid(String detail) {
        return new TicketingException(HttpStatus.BAD_REQUEST, "INVALID_INPUT", detail);
    }

    public static TicketingException notFound(String detail) {
        return new TicketingException(HttpStatus.NOT_FOUND, "NOT_FOUND", detail);
    }

    public static TicketingException conflict(String code, String detail) {
        return new TicketingException(HttpStatus.CONFLICT, code, detail);
    }
}
