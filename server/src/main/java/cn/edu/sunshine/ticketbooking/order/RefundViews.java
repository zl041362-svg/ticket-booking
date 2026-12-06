package cn.edu.sunshine.ticketbooking.order;

import java.time.OffsetDateTime;
import java.util.List;

/** M2.2 退票接口的响应形状。字段与接口契约一一对应。 */
public final class RefundViews {
    private RefundViews() { }

    public record Review(String reviewedBy, OffsetDateTime reviewedAt, String decision, String reason) { }

    public record Processing(String state, int attemptCount, OffsetDateTime lastAttemptAt, String lastErrorCode,
                             boolean resumable) { }

    public record OperatorView(long accountId, String username, String role) { }

    public record RefundView(String refundNo, long amountFen, int ticketCount, OffsetDateTime refundedAt,
                             OperatorView operator) { }

    public record Application(String refundNo, String orderNo, String orderStatus, String status, int attemptNo,
                              OffsetDateTime appliedAt, String applyReason, RefundPolicyView policy,
                              Review review, Processing processing, RefundView refund, boolean replayed) { }

    public record History(String refundNo, String status, int attemptNo, String applyReason) { }

    public record OrderRefund(String orderNo, String orderStatus, String useState, OffsetDateTime refundedAt,
                              Application latest, List<History> history) { }

    public record Applicant(long accountId, String username) { }

    public record QuotaView(int capacity, int available, int reserved, int sold) { }

    public record SessionView(String sessionCode, OffsetDateTime startsAt, OffsetDateTime endsAt,
                              OffsetDateTime salesCutoffAt, QuotaView quota) { }

    public record AmountView(int unitPriceFen, int quantity, long totalPriceFen, long refundAmountFen) { }

    public record TicketView(int ordinal, String ticketCode, String status) { }

    public record Detail(String refundNo, String orderNo, String orderStatus, String useState, String status,
                         int attemptNo, Applicant applicant, OffsetDateTime appliedAt, String applyReason,
                         RefundPolicyView refundPolicy, String refundRuleText, SessionView session,
                         AmountView amount, List<TicketView> tickets, Review review, Processing processing,
                         RefundView refund) { }

    public record ListItem(String refundNo, String orderNo, String sessionCode, String applicant, String status,
                           int attemptNo, OffsetDateTime appliedAt, String applyReason, int ticketCount,
                           long amountFen, String policyCode, String orderStatus) { }

    public record ListPage(List<ListItem> items, long total, int limit, int offset) { }

    public record TaskItem(String refundNo, String orderNo, String orderStatus, String status,
                           Processing processing, OffsetDateTime approvedAt) { }

    public record TaskPage(List<TaskItem> items, long total, int limit, int offset) { }

    public record Approval(String refundNo, String orderNo, String orderStatus, String status, Review review,
                           Processing processing, boolean replayed) { }

    public record Rejection(String refundNo, String orderNo, String orderStatus, String status, Review review,
                            boolean replayed) { }
}
