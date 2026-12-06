package cn.edu.sunshine.ticketbooking.api;

import com.fasterxml.jackson.databind.JsonNode;

public final class TicketingInput {
    private TicketingInput() { }

    public static String text(JsonNode input, String field) {
        JsonNode value = input.path(field);
        if (!value.isTextual()) {
            throw TicketingException.invalid(field + "必须为字符串");
        }
        return value.textValue();
    }
}
