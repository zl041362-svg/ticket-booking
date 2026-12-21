package cn.edu.sunshine.ticketbooking.catalog;

import java.time.OffsetDateTime;

/** Read model for one session and its shared quota. */
public record VisitSession(
        String code,
        String attractionCode,
        String attractionName,
        OffsetDateTime startsAt,
        OffsetDateTime endsAt,
        OffsetDateTime salesCutoffAt,
        Quota quota, boolean canBook, String bookReason, OffsetDateTime nextBoundaryAt,
        java.util.List<Restrictions.Interval> restrictions) {

    public record Quota(int capacity, int available, int reserved, int sold) {
    }
}
