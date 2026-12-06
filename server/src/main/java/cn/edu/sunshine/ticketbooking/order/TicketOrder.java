package cn.edu.sunshine.ticketbooking.order;

import java.time.OffsetDateTime;

public record TicketOrder(String orderNo, String requestId, String status, String sessionCode,
                          String attractionName, String ticketTypeCode, String ticketTypeName, int quantity,
                          int unitPriceFen, long totalPriceFen, OffsetDateTime startsAt, OffsetDateTime endsAt,
                          OffsetDateTime salesCutoffAt, String refundRule, OffsetDateTime createdAt,
                          OffsetDateTime payDeadlineAt, String closeReason, OffsetDateTime closedAt,
                          RefundPolicyView refundPolicy, OffsetDateTime refundedAt, String useState) {

    /** 派生可用状态：冻结与作废都只由订单状态表达，不新增票的物理状态。 */
    public static String useStateOf(String status) {
        return switch (status) {
            case "PAID" -> "USABLE";
            case "REFUND_REVIEWING", "REFUNDING" -> "REFUND_FROZEN";
            case "REFUNDED" -> "REFUNDED";
            case "CLOSED" -> "CLOSED";
            default -> "NOT_PAID";
        };
    }
}
