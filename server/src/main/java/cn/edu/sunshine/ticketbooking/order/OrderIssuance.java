package cn.edu.sunshine.ticketbooking.order;

import java.time.OffsetDateTime;
import java.util.List;

public record OrderIssuance(String orderNo, Payment payment, List<Ticket> tickets, int issuedTicketCount) {
    public record Payment(String paymentNo, String status, long amountFen, OffsetDateTime paidAt) { }

    public record Ticket(String ticketCode, String status, String attractionName,
                         OffsetDateTime startsAt, OffsetDateTime endsAt, int ordinal, boolean canDisplayCode,
                         boolean canRedeem, String redeemReason, OffsetDateTime nextBoundaryAt,
                         OffsetDateTime closureStartsAt, OffsetDateTime closureEndsAt,
                         List<cn.edu.sunshine.ticketbooking.catalog.Restrictions.Interval> restrictions) { }
}
