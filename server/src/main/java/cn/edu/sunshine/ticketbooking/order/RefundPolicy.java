package cn.edu.sunshine.ticketbooking.order;

/**
 * M2.2 结构化退票策略。中文 refund_rule 只用于展示与 V10 回填，资格判定只读本策略代码。
 */
public final class RefundPolicy {
    public static final String FULL_REFUND_BEFORE_START = "FULL_REFUND_BEFORE_START";
    public static final String NO_REFUND = "NO_REFUND";
    public static final String LEGACY_UNSPECIFIED = "LEGACY_UNSPECIFIED";
    public static final String LEGACY_REASON = "成交退票规则原文不在可识别清单内，未自动判定";

    private RefundPolicy() { }

    public static boolean isRefundable(String code) {
        return FULL_REFUND_BEFORE_START.equals(code);
    }

    public static String reason(String code) {
        return LEGACY_UNSPECIFIED.equals(code) ? LEGACY_REASON : null;
    }
}
