package cn.edu.sunshine.ticketbooking.order;

import java.util.regex.Pattern;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import cn.edu.sunshine.ticketbooking.catalog.VisitSessionCode;
import com.fasterxml.jackson.databind.JsonNode;

import static cn.edu.sunshine.ticketbooking.api.TicketingInput.text;

record OrderRequest(String requestId, String sessionCode, String ticketTypeCode, int quantity,
                    Integer expectedUnitPriceFen, String expectedPolicyCode) {
    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    static OrderRequest parse(JsonNode input) {
        String requestId = requireRequestId(text(input, "requestId"));
        String sessionCode = text(input, "sessionCode");
        if (!VisitSessionCode.isValid(sessionCode)) {
            throw TicketingException.invalid("场次编号格式无效");
        }
        String ticketTypeCode = text(input, "ticketTypeCode");
        if (!VisitSessionCode.isValid(ticketTypeCode)) {
            throw TicketingException.invalid("票种编号格式无效");
        }
        JsonNode quantity = input.path("quantity");
        if (!quantity.isIntegralNumber() || !quantity.canConvertToInt() || quantity.intValue() <= 0) {
            throw TicketingException.invalid("购票数量必须为正整数");
        }
        Integer price = null;
        String policy = null;
        if (input.has("expectedUnitPriceFen") || input.has("expectedPolicyCode")) {
            var amount = input.path("expectedUnitPriceFen");
            policy = text(input,"expectedPolicyCode");
            if (!amount.isIntegralNumber() || !amount.canConvertToInt() || amount.intValue()<0 ||
                    !(RefundPolicy.FULL_REFUND_BEFORE_START.equals(policy) || RefundPolicy.NO_REFUND.equals(policy))) {
                throw TicketingException.invalid("请同时提供有效单价和退票策略");
            }
            price = amount.intValue();
        }
        return new OrderRequest(requestId, sessionCode, ticketTypeCode, quantity.intValue(),price,policy);
    }

    static String requireRequestId(String requestId) {
        if (!REQUEST_ID.matcher(requestId).matches()) {
            throw TicketingException.invalid("下单请求标识格式无效");
        }
        return requestId;
    }

    boolean matches(TicketOrder order) {
        return sessionCode.equals(order.sessionCode()) && ticketTypeCode.equals(order.ticketTypeCode())
                && quantity == order.quantity()
                && (expectedUnitPriceFen == null || (expectedUnitPriceFen == order.unitPriceFen()
                    && expectedPolicyCode.equals(order.refundPolicy().code())));
    }
}
