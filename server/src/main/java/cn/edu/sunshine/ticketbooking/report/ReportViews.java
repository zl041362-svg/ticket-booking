package cn.edu.sunshine.ticketbooking.report;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonFormat;

final class ReportViews {
    private ReportViews() { }

    enum Mode { TRADE, VISIT, AS_OF }
    enum QuotaStatus { KNOWN, UNKNOWN, NOT_CREATED }
    enum HistorySource { TRANSITION_LOG, DERIVED, UNKNOWN }

    record Summary(long orderCount, long paymentCount, long paidFen, long refundFen, long netFen,
                   long issued, long voided, long redeemed, Long unused, Long expiredUnused,
                   Long capacity, Long available, Long reserved, Long sold,
                   Map<String, Long> orderStates, Map<String, Long> historySources) { }
    record Session(String sessionCode,
                   @JsonFormat(without = JsonFormat.Feature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE) OffsetDateTime startsAt,
                   @JsonFormat(without = JsonFormat.Feature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE) OffsetDateTime endsAt,
                   QuotaStatus quotaStatus, Summary summary) { }
    record Detail(String kind, String orderNo, String sessionCode, String reference, OffsetDateTime occurredAt,
                  Long amountFen, Long ticketCount, String status, HistorySource historySource,
                  String derivedStatus, boolean historyConflict) { }
    record Totals(Summary summary, List<Session> sessions) { }
    record EventBounds(Long minId, Long maxId, long count) { }
    record Snapshot(Instant computedAt, String pendingWriterCheck, Map<String, EventBounds> eventBounds) { }
    record Result(Mode mode, LocalDate date, String attractionCode, String sessionCode,
                  OffsetDateTime fromInclusive, OffsetDateTime cutoffExclusive, Instant asOf,
                  String closeStatus, Totals recorded, boolean historyDrift, Snapshot snapshot,
                  Summary summary, List<Session> sessions, List<Detail> details, long detailTotal, boolean hasData) { }
}
