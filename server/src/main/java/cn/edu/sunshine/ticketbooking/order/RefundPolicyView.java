package cn.edu.sunshine.ticketbooking.order;

/** 订单/申请响应里对外展示的退票策略快照。 */
public record RefundPolicyView(String code, String source, String reason) {
    public static RefundPolicyView snapshot(String code) {
        return new RefundPolicyView(code, "ORDER_SNAPSHOT", RefundPolicy.reason(code));
    }
}
