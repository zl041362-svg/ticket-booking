package cn.edu.sunshine.ticketbooking.order;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

@Repository
class TicketOrderRepository {
    static final ZoneId TICKETING_ZONE = ZoneId.of("Asia/Shanghai");
    /** 超时关单扫描与退款扫描的系统操作人标识（与票额事件的 actor_ref 同款写法）。 */
    static final String ACTOR_CLOSE_SCAN = "system:close-scan";
    static final String ACTOR_REFUND_SCAN = "system:refund-scan";
    private static final String ORDER_COLUMNS = """
            SELECT id, session_id, order_no, request_id, status, session_code, attraction_name, ticket_type_code,
                   ticket_type_name, quantity, unit_price_fen, total_price_fen, starts_at, ends_at,
                   sales_cutoff_at, refund_rule, created_at_utc, pay_deadline_at_utc, close_reason, closed_at_utc,
                   refund_policy_code, refunded_at_utc
            FROM ticket_orders
            """;

    private final JdbcClient jdbc;

    TicketOrderRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    boolean lockTourist(long id) {
        return jdbc.sql("SELECT id FROM accounts WHERE id = :id AND role = 'TOURIST' FOR UPDATE")
                .param("id", id)
                .query(Long.class)
                .optional().isPresent();
    }

    Optional<TicketOrder> findByRequest(long accountId, String requestId) {
        return jdbc.sql(ORDER_COLUMNS + "WHERE account_id = :accountId AND request_id = :requestId")
                .param("accountId", accountId)
                .param("requestId", requestId)
                .query(TicketOrderRepository::map)
                .optional();
    }

    Optional<TicketOrder> findForTourist(long accountId, String orderNo) {
        return jdbc.sql(ORDER_COLUMNS + "WHERE account_id = :accountId AND order_no = :orderNo")
                .param("accountId", accountId)
                .param("orderNo", orderNo)
                .query(TicketOrderRepository::map)
                .optional();
    }

    Optional<Long> idForTourist(long accountId, String orderNo) {
        return jdbc.sql("SELECT id FROM ticket_orders WHERE account_id = :accountId AND order_no = :orderNo")
                .param("accountId", accountId)
                .param("orderNo", orderNo)
                .query(Long.class)
                .optional();
    }

    Optional<TicketOrder> findForAdmin(String orderNo) {
        return jdbc.sql(ORDER_COLUMNS + "WHERE order_no = :orderNo")
                .param("orderNo", orderNo)
                .query(TicketOrderRepository::map)
                .optional();
    }

    Optional<LockedOrder> lockForTourist(long accountId, String orderNo) {
        return jdbc.sql(ORDER_COLUMNS + "WHERE account_id = :accountId AND order_no = :orderNo FOR UPDATE")
                .param("accountId", accountId)
                .param("orderNo", orderNo)
                .query((row, index) -> new LockedOrder(row.getLong("id"), row.getLong("session_id"), map(row, index)))
                .optional();
    }

    Optional<LockedOrder> lockById(long id) {
        return jdbc.sql(ORDER_COLUMNS + "WHERE id = :id FOR UPDATE")
                .param("id", id)
                .query((row, index) -> new LockedOrder(row.getLong("id"), row.getLong("session_id"), map(row, index)))
                .optional();
    }

    Optional<Long> ownerId(long orderId) {
        return jdbc.sql("SELECT account_id FROM ticket_orders WHERE id = :id")
                .param("id", orderId).query(Long.class).optional();
    }

    java.util.List<Long> expiredCandidateIds(java.time.LocalDateTime nowUtc, int limit) {
        return jdbc.sql("""
                SELECT id FROM ticket_orders
                WHERE status = 'PENDING_PAYMENT' AND pay_deadline_at_utc <= :now
                ORDER BY pay_deadline_at_utc, id LIMIT :limit
                """).param("now", nowUtc).param("limit", limit).query(Long.class).list();
    }

    Optional<Long> otherCloseRequest(long accountId, String requestId) {
        return jdbc.sql("SELECT id FROM ticket_orders WHERE account_id = :accountId AND close_request_id = :requestId")
                .param("accountId", accountId).param("requestId", requestId).query(Long.class).optional();
    }

    void markClosed(long id, String reason, LocalDateTime closedAtUtc, String requestId) {
        int updated = jdbc.sql("""
                UPDATE ticket_orders SET status = 'CLOSED', close_reason = :reason,
                    closed_at_utc = :closedAt, close_request_id = :requestId
                WHERE id = :id AND status = 'PENDING_PAYMENT'
                """).param("id", id).param("reason", reason).param("closedAt", closedAtUtc)
                .param("requestId", requestId).update();
        if (updated != 1) {
            throw new IllegalStateException("待支付订单状态已改变");
        }
    }

    void markPaid(long id) {
        int updated = jdbc.sql("UPDATE ticket_orders SET status = 'PAID' WHERE id = :id AND status = 'PENDING_PAYMENT'")
                .param("id", id).update();
        if (updated != 1) {
            throw new IllegalStateException("待支付订单状态已改变");
        }
    }

    void markRefundReviewing(long id) {
        int updated = jdbc.sql("""
                UPDATE ticket_orders SET status = 'REFUND_REVIEWING'
                WHERE id = :id AND status = 'PAID'
                """).param("id", id).update();
        if (updated != 1) {
            throw new IllegalStateException("已支付订单状态已改变");
        }
    }

    void markRefunding(long id) {
        int updated = jdbc.sql("""
                UPDATE ticket_orders SET status = 'REFUNDING'
                WHERE id = :id AND status = 'REFUND_REVIEWING'
                """).param("id", id).update();
        if (updated != 1) {
            throw new IllegalStateException("申请审核状态已改变");
        }
    }

    void markPaidFromReview(long id) {
        int updated = jdbc.sql("""
                UPDATE ticket_orders SET status = 'PAID'
                WHERE id = :id AND status = 'REFUND_REVIEWING'
                """).param("id", id).update();
        if (updated != 1) {
            throw new IllegalStateException("申请审核状态已改变");
        }
    }

    void markRefunded(long id, LocalDateTime refundedAtUtc) {
        int updated = jdbc.sql("""
                UPDATE ticket_orders SET status = 'REFUNDED', refunded_at_utc = :refundedAt
                WHERE id = :id AND status = 'REFUNDING'
                """).param("id", id).param("refundedAt", refundedAtUtc).update();
        if (updated != 1) {
            throw new IllegalStateException("退款订单状态已改变");
        }
    }

    void markPaidFromRefund(long id) {
        int updated = jdbc.sql("""
                UPDATE ticket_orders SET status = 'PAID'
                WHERE id = :id AND status = 'REFUNDING'
                """).param("id", id).update();
        if (updated != 1) {
            throw new IllegalStateException("退款订单状态已改变");
        }
    }

    record LockedOrder(long id, long sessionId, TicketOrder order) { }

    /**
     * 追加一行订单状态转换流水（V14）。
     *
     * <p>所有调用点都在持有该订单行锁的事务内（{@code ORDER_CREATED} 是刚插入、尚不可见的行），
     * 所以 {@code MAX(seq_no)} 读到的一定是本订单已提交的最大序号，不会与并发写入撞号。
     * 业务时刻由调用方传入：必须与该次业务变更写进其他表的时刻取自同一个 {@code clock.instant()}，
     * 本方法不再取时。
     */
    void recordTransition(long orderId, String eventKind, String fromStatus, String toStatus,
                          LocalDateTime occurredAtUtc, String actorRef, String requestId,
                          String sourceRef, String reason) {
        Integer nextSeq = jdbc.sql("""
                SELECT COALESCE(MAX(seq_no), 0) + 1 FROM order_state_transitions WHERE order_id = :id
                """).param("id", orderId).query(Integer.class).single();
        // 写入时刻显式取 UTC_TIMESTAMP(6)，与 V13 ticket_redemptions 同源。
        // 不能用 CURRENT_TIMESTAMP / NOW()：会话时区为 SYSTEM（本机 +08），会写出北京时间的值却标 UTC。
        jdbc.sql("""
                INSERT INTO order_state_transitions (
                    order_id, seq_no, event_kind, from_status, to_status, occurred_at_utc,
                    recorded_at_utc, actor_ref, request_id, source_ref, reason
                ) VALUES (
                    :orderId, :seqNo, :kind, :fromStatus, :toStatus, :occurredAt,
                    UTC_TIMESTAMP(6), :actorRef, :requestId, :sourceRef, :reason
                )
                """)
                .param("orderId", orderId)
                .param("seqNo", nextSeq == null ? 0 : nextSeq)
                .param("kind", eventKind)
                .param("fromStatus", fromStatus)
                .param("toStatus", toStatus)
                .param("occurredAt", occurredAtUtc)
                .param("actorRef", actorRef)
                .param("requestId", requestId)
                .param("sourceRef", sourceRef)
                .param("reason", reason)
                .update();
    }

    /** 把业务时刻（服务端 {@code Clock} 的 {@code Instant}）换成审计列使用的 UTC 本地值。 */
    static LocalDateTime utcOf(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    long insert(long accountId, long sessionId, TicketOrder order) {
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO ticket_orders (
                    order_no, account_id, request_id, session_id, session_code, attraction_name, ticket_type_code,
                    ticket_type_name, quantity, unit_price_fen, total_price_fen, starts_at, ends_at, sales_cutoff_at,
                    refund_rule, created_at_utc, pay_deadline_at_utc, status, refund_policy_code
                ) VALUES (
                    :number, :accountId, :requestId, :sessionId, :sessionCode, :attractionName, :ticketTypeCode,
                    :ticketTypeName, :quantity, :unitPrice, :totalPrice, :startsAt, :endsAt, :salesCutoffAt,
                    :refundRule, :createdAtUtc, :payDeadlineAtUtc, :status, :refundPolicyCode
                )
                """)
                .param("number", order.orderNo())
                .param("accountId", accountId)
                .param("requestId", order.requestId())
                .param("sessionId", sessionId)
                .param("sessionCode", order.sessionCode())
                .param("attractionName", order.attractionName())
                .param("ticketTypeCode", order.ticketTypeCode())
                .param("ticketTypeName", order.ticketTypeName())
                .param("quantity", order.quantity())
                .param("unitPrice", order.unitPriceFen())
                .param("totalPrice", order.totalPriceFen())
                .param("startsAt", order.startsAt().toLocalDateTime())
                .param("endsAt", order.endsAt().toLocalDateTime())
                .param("salesCutoffAt", order.salesCutoffAt().toLocalDateTime())
                .param("refundRule", order.refundRule())
                .param("createdAtUtc", order.createdAt().withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime())
                .param("payDeadlineAtUtc", order.payDeadlineAt().withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime())
                .param("status", order.status())
                .param("refundPolicyCode", order.refundPolicy().code())
                .update(keys, "id");
        return keys.getKeyAs(Number.class).longValue();
    }

    private static TicketOrder map(ResultSet row, int index) throws SQLException {
        String status = row.getString("status");
        LocalDateTime refundedAt = row.getObject("refunded_at_utc", LocalDateTime.class);
        return new TicketOrder(row.getString("order_no"), row.getString("request_id"), status,
                row.getString("session_code"), row.getString("attraction_name"), row.getString("ticket_type_code"),
                row.getString("ticket_type_name"), row.getInt("quantity"), row.getInt("unit_price_fen"),
                row.getLong("total_price_fen"), readDate(row, "starts_at").atZone(TICKETING_ZONE).toOffsetDateTime(),
                readDate(row, "ends_at").atZone(TICKETING_ZONE).toOffsetDateTime(),
                readDate(row, "sales_cutoff_at").atZone(TICKETING_ZONE).toOffsetDateTime(),
                row.getString("refund_rule"),
                readDate(row, "created_at_utc").atOffset(ZoneOffset.UTC).atZoneSameInstant(TICKETING_ZONE).toOffsetDateTime(),
                readDate(row, "pay_deadline_at_utc").atOffset(ZoneOffset.UTC).atZoneSameInstant(TICKETING_ZONE).toOffsetDateTime(),
                row.getString("close_reason"), row.getObject("closed_at_utc", LocalDateTime.class) == null ? null :
                    readDate(row, "closed_at_utc").atOffset(ZoneOffset.UTC).atZoneSameInstant(TICKETING_ZONE).toOffsetDateTime(),
                RefundPolicyView.snapshot(row.getString("refund_policy_code")),
                refundedAt == null ? null
                        : refundedAt.atOffset(ZoneOffset.UTC).atZoneSameInstant(TICKETING_ZONE).toOffsetDateTime(),
                TicketOrder.useStateOf(status));
    }

    private static LocalDateTime readDate(ResultSet row, String name) throws SQLException {
        return row.getObject(name, LocalDateTime.class);
    }
}
