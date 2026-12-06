package cn.edu.sunshine.ticketbooking.api;

import org.springframework.http.HttpStatus;

public class TicketingException extends RuntimeException {
    private final HttpStatus status;
    private final String code;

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
