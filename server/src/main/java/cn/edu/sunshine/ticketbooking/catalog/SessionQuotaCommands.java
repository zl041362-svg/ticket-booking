package cn.edu.sunshine.ticketbooking.catalog;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import cn.edu.sunshine.ticketbooking.report.ReportWriteGate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SessionQuotaCommands {

    private final JdbcClient jdbc;
    private final Clock clock;
    private final ReportWriteGate reportWriteGate;

    SessionQuotaCommands(JdbcClient jdbc, Clock clock, ReportWriteGate reportWriteGate) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.reportWriteGate = reportWriteGate;
    }

    @Transactional
    public SessionQuota create(NewSession command) {
        return create(command, null);
    }

    @Transactional
    public SessionQuota create(NewSession command, String reason) {
        reportWriteGate.enterWriter();
        if (reason != null) {
            requireText(reason, 255, "建场原因");
        }
        SessionQuota opening = new SessionQuota(command.capacity(), 0, 0);
        jdbc.sql("""
                INSERT INTO visit_sessions (
                    code, attraction_id, starts_at, ends_at, sales_cutoff_at, capacity
                )
                VALUES (:code, :attractionId, :starts, :ends, :cutoff, :capacity)
                """)
                .param("code", command.code())
                .param("attractionId", command.attractionId())
                .param("starts", command.startsAt())
                .param("ends", command.endsAt())
                .param("cutoff", command.salesCutoffAt())
                .param("capacity", opening.capacity())
                .update();
        long sessionId = jdbc.sql("SELECT id FROM visit_sessions WHERE code = :code")
                .param("code", command.code())
                .query(Long.class)
                .single();
        append(sessionId, "CREATED", nowUtc(), opening, null, command.actorRef(), reason, null);
        return opening;
    }

    @Transactional
    public SessionQuota adjust(Adjustment command) {
        return apply(command).after();
    }

    @Transactional
    public AdjustmentResult adjustDetailed(Adjustment command) {
        return apply(command);
    }

    private AdjustmentResult apply(Adjustment command) {
        reportWriteGate.enterWriter();
        Current current = jdbc.sql("""
                SELECT id, capacity, reserved_count, sold_count
                FROM visit_sessions WHERE code = :code FOR UPDATE
                """)
                .param("code", command.sessionCode())
                .query(Current.class)
                .optional()
                .orElseThrow(SessionNotFound::new);
        var prior = jdbc.sql("""
                SELECT id, occurred_at_utc, capacity, reserved_count, sold_count, actor_ref, reason
                FROM session_quota_events WHERE session_id = :id AND command_id = :command FOR UPDATE
                """)
                .param("id", current.id())
                .param("command", command.commandId())
                .query(AppliedAdjustment.class)
                .optional();
        if (prior.isPresent()) {
            AppliedAdjustment applied = prior.get();
            if (!applied.matches(command)) {
                throw new AdjustmentConflict();
            }
            SessionQuota after = new SessionQuota(applied.capacity(), applied.reservedCount(), applied.soldCount());
            SessionQuota before = previousState(current.id(), applied.occurredAtUtc(), applied.id());
            return new AdjustmentResult(before, after, applied.occurredAtUtc(), true);
        }

        long allocated = (long) current.reservedCount() + current.soldCount();
        if (command.newCapacity() < allocated) {
            throw new QuotaBelowCommitted(command.newCapacity(), current.reservedCount(), current.soldCount());
        }
        if (command.newCapacity() == current.capacity()) {
            throw new CapacityUnchanged();
        }

        SessionQuota before = new SessionQuota(current.capacity(), current.reservedCount(), current.soldCount());
        SessionQuota after = new SessionQuota(command.newCapacity(), current.reservedCount(), current.soldCount());
        LocalDateTime occurredAt = nowUtc();
        verifyEventTime(current.id(), occurredAt);
        jdbc.sql("UPDATE visit_sessions SET capacity = :capacity WHERE id = :id")
                .param("capacity", after.capacity())
                .param("id", current.id())
                .update();
        append(current.id(), "CAPACITY_ADJUSTED", occurredAt, after,
                command.commandId(), command.actorRef(), command.reason(), null);
        return new AdjustmentResult(before, after, occurredAt, false);
    }

    private SessionQuota previousState(long sessionId, LocalDateTime occurredAt, long eventId) {
        return jdbc.sql("""
                SELECT capacity, reserved_count, sold_count FROM session_quota_events
                WHERE session_id = :id
                  AND (occurred_at_utc < :occurredAt OR (occurred_at_utc = :occurredAt AND id < :eventId))
                ORDER BY occurred_at_utc DESC, id DESC LIMIT 1
                """)
                .param("id", sessionId)
                .param("occurredAt", occurredAt)
                .param("eventId", eventId)
                .query((row, index) -> new SessionQuota(row.getInt("capacity"),
                        row.getInt("reserved_count"), row.getInt("sold_count")))
                .optional()
                .orElseThrow(() -> new IllegalStateException("场次缺少期初票额记录"));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<BookingSlot> lockBookingSlot(String code) {
        return lockSlot("code", code);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<BookingSlot> lockBookingSlot(long sessionId) {
        return lockSlot("id", sessionId);
    }

    private Optional<BookingSlot> lockSlot(String column, Object value) {
        return jdbc.sql("""
                SELECT id, attraction_id, starts_at, ends_at, sales_cutoff_at, capacity, reserved_count, sold_count
                FROM visit_sessions WHERE %s = :value FOR UPDATE
                """.formatted(column))
                .param("value", value)
                .query((row, index) -> new BookingSlot(row.getLong("id"), row.getLong("attraction_id"),
                        row.getObject("starts_at", LocalDateTime.class),
                        row.getObject("ends_at", LocalDateTime.class),
                        row.getObject("sales_cutoff_at", LocalDateTime.class),
                        new SessionQuota(row.getInt("capacity"), row.getInt("reserved_count"), row.getInt("sold_count"))))
                .optional();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void reserveForOrder(BookingSlot slot, long orderId, long accountId, int quantity, Instant businessTime) {
        if (quantity <= 0 || quantity > slot.quota().available()) {
            throw new IllegalArgumentException("预留数量超过场次可用票额");
        }
        SessionQuota before = slot.quota();
        SessionQuota after = new SessionQuota(before.capacity(), before.reservedCount() + quantity, before.soldCount());
        recordOrderChange(slot, after, orderId, accountId, businessTime, "ORDER_RESERVED", "下单占票");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void sellReservedForOrder(BookingSlot slot, long orderId, long accountId, int quantity, Instant businessTime) {
        SessionQuota before = slot.quota();
        if (quantity <= 0 || quantity > before.reservedCount()) {
            throw new IllegalStateException("支付订单的预留票额不足");
        }
        SessionQuota after = new SessionQuota(before.capacity(), before.reservedCount() - quantity, before.soldCount() + quantity);
        recordOrderChange(slot, after, orderId, accountId, businessTime, "ORDER_PAID", "模拟支付出票");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void releaseReservedForOrder(BookingSlot slot, long orderId, long accountId, int quantity,
                                        Instant businessTime, String closeReason) {
        SessionQuota before = slot.quota();
        if (quantity <= 0 || quantity > before.reservedCount()) {
            throw new IllegalStateException("关单订单的预留票额不足");
        }
        SessionQuota after = new SessionQuota(before.capacity(), before.reservedCount() - quantity, before.soldCount());
        recordOrderChange(slot, after, orderId, accountId, businessTime, "ORDER_CLOSED", closeReason);
    }

    /** 整单退款成功时把已售回补为可用，一单只写一条 ORDER_REFUNDED 事件（由唯一键兜底）。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public void refundSoldForOrder(BookingSlot slot, long orderId, long accountId, int quantity,
                                   Instant businessTime, String reason) {
        SessionQuota before = slot.quota();
        if (quantity <= 0 || quantity > before.soldCount()) {
            throw new IllegalStateException("退款订单的已售票额不足");
        }
        SessionQuota after = new SessionQuota(before.capacity(), before.reservedCount(), before.soldCount() - quantity);
        recordOrderChange(slot, after, orderId, accountId, businessTime, "ORDER_REFUNDED", reason);
    }

    private void recordOrderChange(BookingSlot slot, SessionQuota after, long orderId, long accountId,
                                   Instant businessTime, String kind, String reason) {
        LocalDateTime occurredAt = LocalDateTime.ofInstant(businessTime, ZoneOffset.UTC);
        verifyEventTime(slot.id(), occurredAt);
        SessionQuota before = slot.quota();
        int changed = jdbc.sql("""
                UPDATE visit_sessions SET reserved_count = :newReserved, sold_count = :newSold
                WHERE id = :id AND capacity = :capacity AND reserved_count = :reserved AND sold_count = :sold
                """)
                .param("id", slot.id())
                .param("newReserved", after.reservedCount())
                .param("newSold", after.soldCount())
                .param("capacity", before.capacity())
                .param("reserved", before.reservedCount())
                .param("sold", before.soldCount())
                .update();
        if (changed != 1) {
            throw new IllegalStateException("订单处理时场次票额已改变");
        }
        append(slot.id(), kind, occurredAt, after, null, "account:" + accountId, reason, orderId);
    }

    private LocalDateTime nowUtc() {
        return LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
    }

    private void verifyEventTime(long sessionId, LocalDateTime occurredAt) {
        // Read the latest committed record even when this command joins an older transaction snapshot.
        var latest = jdbc.sql("""
                SELECT occurred_at_utc FROM session_quota_events
                WHERE session_id = :id
                ORDER BY occurred_at_utc DESC, id DESC
                LIMIT 1 FOR UPDATE
                """)
                .param("id", sessionId)
                .query(LocalDateTime.class)
                .optional();
        if (latest.isPresent() && occurredAt.isBefore(latest.get())) {
            throw new ClockOutOfSync();
        }
    }

    private void append(long sessionId, String kind, LocalDateTime occurredAt, SessionQuota state,
                        String commandId, String actorRef, String reason, Long orderId) {
        jdbc.sql("""
                INSERT INTO session_quota_events (
                    session_id, event_kind, occurred_at_utc, capacity, reserved_count, sold_count,
                    command_id, actor_ref, reason, order_id
                ) VALUES (:id, :kind, :occurredAt, :capacity, :reserved, :sold, :command, :actor, :reason, :orderId)
                """)
                .param("id", sessionId)
                .param("kind", kind)
                .param("occurredAt", occurredAt)
                .param("capacity", state.capacity())
                .param("reserved", state.reservedCount())
                .param("sold", state.soldCount())
                .param("command", commandId)
                .param("actor", actorRef)
                .param("reason", reason)
                .param("orderId", orderId)
                .update();
    }

    public record BookingSlot(long id, long attractionId, LocalDateTime startsAt, LocalDateTime endsAt, LocalDateTime salesCutoffAt,
                              SessionQuota quota) { }

    public static final class ClockOutOfSync extends IllegalStateException {
        private ClockOutOfSync() {
            super("系统时间早于最近的票额记录，请校准时钟后再重试");
        }
    }

    public static final class SessionNotFound extends IllegalArgumentException {
        public SessionNotFound() {
            super("场次不存在");
        }
    }

    public static final class QuotaBelowCommitted extends IllegalArgumentException {
        private final int newCapacity;
        private final int reserved;
        private final int sold;

        public QuotaBelowCommitted(int newCapacity, int reserved, int sold) {
            super("新上限 " + newCapacity + " 低于当前预留 " + reserved + " 与已售 " + sold
                    + " 之和 " + ((long) reserved + sold));
            this.newCapacity = newCapacity;
            this.reserved = reserved;
            this.sold = sold;
        }

        public int newCapacity() {
            return newCapacity;
        }

        public int reserved() {
            return reserved;
        }

        public int sold() {
            return sold;
        }
    }

    public static final class CapacityUnchanged extends IllegalArgumentException {
        public CapacityUnchanged() {
            super("票额上限未变化");
        }
    }

    public static final class AdjustmentConflict extends IllegalArgumentException {
        public AdjustmentConflict() {
            super("该请求标识已用于其他调额内容");
        }
    }

    public record AdjustmentResult(SessionQuota before, SessionQuota after,
                                   LocalDateTime adjustedAtUtc, boolean replayed) { }

    private record Current(long id, int capacity, int reservedCount, int soldCount) { }

    private record AppliedAdjustment(long id, LocalDateTime occurredAtUtc, int capacity, int reservedCount,
                                     int soldCount, String actorRef, String reason) {
        boolean matches(Adjustment command) {
            return capacity == command.newCapacity()
                    && Objects.equals(actorRef, command.actorRef())
                    && Objects.equals(reason, command.reason());
        }
    }

    public record NewSession(String code, long attractionId, LocalDateTime startsAt,
                             LocalDateTime endsAt, LocalDateTime salesCutoffAt, int capacity,
                             String actorRef) {
        public NewSession {
            VisitSessionCode.requireValid(code);
            requireText(actorRef, 64, "操作人");
        }
    }

    public record Adjustment(String sessionCode, String commandId, String actorRef,
                             String reason, int newCapacity) {
        public Adjustment {
            VisitSessionCode.requireValid(sessionCode);
            requireText(commandId, 64, "请求标识");
            if (!commandId.matches("[A-Za-z0-9_-]+")) {
                throw new IllegalArgumentException("请求标识格式无效");
            }
            requireText(actorRef, 64, "操作人");
            requireText(reason, 255, "调额原因");
        }
    }

    private static void requireText(String value, int limit, String label) {
        if (value == null || value.isBlank() || value.length() > limit) {
            throw new IllegalArgumentException(label + "不能为空且长度不能超过 " + limit);
        }
    }
}
