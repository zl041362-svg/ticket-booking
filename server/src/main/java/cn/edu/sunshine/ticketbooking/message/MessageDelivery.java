package cn.edu.sunshine.ticketbooking.message;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/** A durable, independent consumer of committed ticketing facts. */
@Service
public class MessageDelivery {
    private static final DateTimeFormatter DISPLAY = DateTimeFormatter.ofPattern("MM-dd HH:mm");
    private final JdbcClient jdbc;
    private final Clock clock;

    MessageDelivery(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    LocalDateTime nowUtc() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void discover() {
        var now = nowUtc();
        // Revisit the committed set instead of advancing a maximum row ID. A lower ID can commit later.
        jdbc.sql("""
                INSERT INTO visitor_message_tasks
                  (order_id,message_type,source_type,source_key,source_id,event_at_utc,next_attempt_at_utc)
                SELECT t.order_id,t.event_kind,'ORDER_TRANSITION',
                       CASE WHEN t.event_kind='PAYMENT_SUCCEEDED' THEN p.payment_no ELSE t.source_ref END,
                       t.id,t.occurred_at_utc,:now
                FROM order_state_transitions t LEFT JOIN mock_payments p ON p.order_id=t.order_id
                CROSS JOIN visitor_message_settings s
                WHERE t.event_kind IN ('PAYMENT_SUCCEEDED','REFUND_REJECTED','REFUND_SUCCEEDED','REFUND_FAILED_RESTORED')
                  AND t.recorded_at_utc >= s.activated_at_utc
                  AND ((t.event_kind='PAYMENT_SUCCEEDED' AND p.payment_no IS NOT NULL)
                       OR (t.event_kind<>'PAYMENT_SUCCEEDED' AND t.source_ref IS NOT NULL AND t.source_ref<>''))
                  AND NOT EXISTS (
                    SELECT 1 FROM visitor_message_tasks q WHERE q.order_id=t.order_id
                    AND q.message_type=t.event_kind AND q.source_type='ORDER_TRANSITION'
                    AND q.source_key=CASE WHEN t.event_kind='PAYMENT_SUCCEEDED' THEN p.payment_no ELSE t.source_ref END)
                ON DUPLICATE KEY UPDATE id=visitor_message_tasks.id
                """).param("now", now).update();

        jdbc.sql("""
                INSERT INTO visitor_message_tasks
                  (order_id,message_type,source_type,source_key,source_id,event_at_utc,next_attempt_at_utc)
                SELECT o.id,'ENTRY_REMINDER','REMINDER_WINDOW','ENTRY',NULL,
                       DATE_SUB(o.starts_at, INTERVAL 10 HOUR),:now
                FROM ticket_orders o
                WHERE o.status='PAID' AND o.starts_at > :local
                  AND o.starts_at <= DATE_ADD(:local, INTERVAL 2 HOUR)
                  AND EXISTS (SELECT 1 FROM electronic_tickets t WHERE t.order_id=o.id AND t.status='UNUSED')
                  AND NOT EXISTS (
                    SELECT 1 FROM visitor_message_tasks q WHERE q.order_id=o.id
                       AND q.message_type='ENTRY_REMINDER' AND q.source_type='REMINDER_WINDOW' AND q.source_key='ENTRY')
                ON DUPLICATE KEY UPDATE id=visitor_message_tasks.id
                """).param("now", now).param("local", now.plusHours(8)).update();

        // The M5.8 publisher will write these existing committed events in its announcement transaction.
        // Existing orders are matched using the original order interval and publication time.
        jdbc.sql("""
                INSERT INTO visitor_message_tasks
                  (order_id,message_type,source_type,source_key,source_id,event_at_utc,next_attempt_at_utc)
                SELECT o.id,IF(e.event_kind='PUBLISHED','CLOSURE','RECOVERY'),'CLOSURE_EVENT',
                       CAST(e.id AS CHAR),e.id,e.occurred_at_utc,:now
                FROM closure_events e JOIN attraction_closures c ON c.id=e.closure_id
                JOIN visit_sessions v ON v.attraction_id=c.attraction_id
                JOIN ticket_orders o ON o.session_id=v.id
                CROSS JOIN visitor_message_settings s
                WHERE c.kind='TEMPORARY_CLOSURE' AND e.occurred_at_utc >= s.activated_at_utc
                  AND o.starts_at < c.ends_at AND o.ends_at > c.starts_at
                  AND o.created_at_utc <= c.published_at_utc
                  AND NOT EXISTS (SELECT 1 FROM visitor_message_tasks q
                    WHERE q.order_id=o.id AND q.source_type='CLOSURE_EVENT'
                      AND q.source_key=CAST(e.id AS CHAR)
                      AND q.message_type=IF(e.event_kind='PUBLISHED','CLOSURE','RECOVERY'))
                ON DUPLICATE KEY UPDATE id=visitor_message_tasks.id
                """).param("now", now).update();
    }

    List<Long> dueIds() {
        return jdbc.sql("""
                SELECT id FROM visitor_message_tasks
                WHERE state='PENDING' AND next_attempt_at_utc <= ?
                ORDER BY next_attempt_at_utc,event_at_utc,id LIMIT 500
                """).param(nowUtc()).query(Long.class).list();
    }

    private record Task(long id, long orderId, String type, String sourceType, String key,
                        Long sourceId, LocalDateTime eventAt, LocalDateTime dueAt, String state) {}
    private record Order(long id, long account, long attraction, String name, String status,
                         LocalDateTime start, LocalDateTime end, LocalDateTime deadline, int unused) {}
    private record Interval(LocalDateTime start, LocalDateTime end) {}
    private record Closure(long id, String event, LocalDateTime from, LocalDateTime to,
                           LocalDateTime published, LocalDateTime reopened, String reason) {}
    private record Notice(String title, String body, String target) {}

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void deliver(long id) {
        var task = jdbc.sql("""
                SELECT id,order_id,message_type,source_type,source_key,source_id,event_at_utc,next_attempt_at_utc,state
                FROM visitor_message_tasks WHERE id=? FOR UPDATE
                """).param(id).query((r,i) -> new Task(r.getLong(1),r.getLong(2),r.getString(3),
                r.getString(4),r.getString(5),r.getObject(6,Long.class),time(r,7),time(r,8),r.getString(9))).single();
        var now = nowUtc();
        if (!"PENDING".equals(task.state()) || task.dueAt().isAfter(now)) return;
        // Read the latest committed facts. No write or lock on trade, refund or quota rows.
        var order = jdbc.sql("""
                SELECT o.id,o.account_id,v.attraction_id,o.attraction_name,o.status,o.starts_at,o.ends_at,
                       o.pay_deadline_at_utc,
                       (SELECT COUNT(*) FROM electronic_tickets t WHERE t.order_id=o.id AND t.status='UNUSED')
                FROM ticket_orders o JOIN visit_sessions v ON v.id=o.session_id WHERE o.id=?
                """).param(task.orderId()).query((r,i) -> new Order(r.getLong(1),r.getLong(2),r.getLong(3),
                r.getString(4),r.getString(5),time(r,6),time(r,7),time(r,8),r.getInt(9))).single();
        Notice notice = switch (task.type()) {
            case "PAYMENT_SUCCEEDED" -> new Notice("支付成功", order.name()+"订单已支付，电子票已生成。", "TICKET");
            case "REFUND_REJECTED" -> new Notice("退票申请未通过", order.name()+"退票申请已驳回，请查看订单中的审核说明。", "ORDER");
            case "REFUND_SUCCEEDED" -> new Notice("退款成功", order.name()+"整单退款已完成，相关电子票已作废。", "ORDER");
            case "REFUND_FAILED_RESTORED" -> new Notice("退款未完成", order.name()+"模拟退款最终失败，订单已恢复为已支付，请查看处理原因。", "ORDER");
            case "ENTRY_REMINDER" -> reminder(task, order, now);
            case "CLOSURE", "RECOVERY" -> closure(task, order, now);
            default -> throw new IllegalStateException("unknown message type");
        };
        if (notice == null) return; // The decision has already skipped or deferred the task.
        jdbc.sql("""
                INSERT INTO visitor_messages(task_id,account_id,order_id,message_type,source_type,source_key,
                  title,content,target,created_at_utc)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """).params(id,order.account(),order.id(),task.type(),task.sourceType(),task.key(),
                notice.title(),notice.body(),notice.target(),now).update();
        finish(id, "SENT");
    }

    private Notice reminder(Task task, Order order, LocalDateTime now) {
        var local = now.plusHours(8);
        if (!local.isBefore(order.start()) || "CLOSED".equals(order.status()) || "REFUNDED".equals(order.status())
                || order.unused() == 0) return skip(task.id());
        if (!"PAID".equals(order.status()) || local.isBefore(order.start().minusHours(2))) return defer(task.id(), now);
        List<Interval> intervals = activeIntervals(order, now);
        List<Interval> merged = new ArrayList<>();
        for (var interval : intervals) {
            var start = interval.start().isBefore(order.start()) ? order.start() : interval.start();
            var end = interval.end().isAfter(order.end()) ? order.end() : interval.end();
            if (!merged.isEmpty() && !start.isAfter(merged.get(merged.size()-1).end())) {
                var last = merged.remove(merged.size()-1);
                merged.add(new Interval(last.start(), end.isAfter(last.end()) ? end : last.end()));
            } else merged.add(new Interval(start,end));
        }
        if (merged.size() == 1 && merged.get(0).start().equals(order.start()) && merged.get(0).end().equals(order.end()))
            return defer(task.id(), now); // A release before opening may make the reminder applicable.
        String text = order.name()+"即将开场，入园时段 "+format(order.start())+" 至 "+format(order.end())+"（北京时间）。";
        if (!merged.isEmpty()) {
            String windows = String.join("、", merged.stream().map(i -> format(i.start())+" 至 "+format(i.end())).toList());
            // Bound the message for very large announcement sets.
            if (windows.length() > 1000) windows = windows.substring(0, 1000)+"…";
            text += "临时闭园限制时段："+windows+"，请查看订单最新状态。";
        }
        return new Notice("入园提醒", text, "TICKET");
    }

    private List<Interval> activeIntervals(Order order, LocalDateTime atUtc) {
        return jdbc.sql("""
                SELECT starts_at,ends_at FROM attraction_closures
                WHERE attraction_id=? AND kind='TEMPORARY_CLOSURE'
                  AND starts_at < ? AND ends_at > ? AND ends_at > ?
                  AND published_at_utc <= ? AND (reopened_at_utc IS NULL OR reopened_at_utc > ?)
                ORDER BY starts_at,ends_at
                """).params(order.attraction(),order.end(),order.start(),atUtc.plusHours(8),atUtc,atUtc)
                .query((r,i)->new Interval(time(r,1),time(r,2))).list();
    }

    private Notice closure(Task task, Order order, LocalDateTime now) {
        var local = now.plusHours(8);
        boolean pending = "PENDING_PAYMENT".equals(order.status()) && now.isBefore(order.deadline());
        boolean paid = "PAID".equals(order.status()) && order.unused() > 0;
        if (!local.isBefore(order.end()) || (!pending && !paid)) return skip(task.id());
        var closure = jdbc.sql("""
                SELECT c.id,e.event_kind,c.starts_at,c.ends_at,c.published_at_utc,c.reopened_at_utc,c.reason
                FROM closure_events e JOIN attraction_closures c ON c.id=e.closure_id
                WHERE e.id=? AND c.kind='TEMPORARY_CLOSURE'
                """).param(task.sourceId()).query((r,i) -> new Closure(r.getLong(1),r.getString(2),
                time(r,3),time(r,4),time(r,5),time(r,6),r.getString(7))).optional().orElse(null);
        if (closure == null) return skip(task.id());
        boolean ended = !local.isBefore(closure.to()) || (closure.reopened()!=null && !now.isBefore(closure.reopened()));
        if ("CLOSURE".equals(task.type())) {
            if (ended || !"PUBLISHED".equals(closure.event())) return skip(task.id());
            String action = pending ? "原订单暂不可付款，可主动取消或等待原期限。" :
                    "闭园期间暂停入园，其他时段请按原票有效时间与实时状态使用。";
            return new Notice("景点临时闭园", order.name()+"闭园时段 "+format(closure.from())+" 至 "+
                    format(closure.to())+"（北京时间）。原因："+closure.reason()+"。"+action,"ORDER");
        }
        // A recovery applies only at an actual release, and is obsolete while another relevant restriction remains.
        if (!ended || "PUBLISHED".equals(closure.event()) || !activeIntervals(order, now).isEmpty()
                || !activeIntervals(order, task.eventAt()).isEmpty()) return skip(task.id());
        // For simultaneous endings, keep the final event for this order.
        long laterTie = jdbc.sql("""
                SELECT COUNT(*) FROM closure_events e JOIN attraction_closures c ON c.id=e.closure_id
                WHERE c.attraction_id=? AND c.kind='TEMPORARY_CLOSURE'
                  AND c.starts_at < ? AND c.ends_at > ?
                  AND e.event_kind IN ('REOPENED','ENDED') AND e.occurred_at_utc=? AND e.id>?
                """).params(order.attraction(),order.end(),order.start(),task.eventAt(),task.sourceId()).query(Long.class).single();
        if (laterTie>0) return skip(task.id());
        long unresolved = jdbc.sql("""
                SELECT COUNT(*) FROM visitor_message_tasks c
                WHERE c.order_id=? AND c.message_type='CLOSURE' AND c.state='SENT'
                  AND c.event_at_utc <= ?
                  AND NOT EXISTS (SELECT 1 FROM visitor_message_tasks r WHERE r.order_id=c.order_id
                    AND r.message_type='RECOVERY' AND r.state='SENT' AND r.event_at_utc >= c.event_at_utc)
                """).params(order.id(),task.eventAt()).query(Long.class).single();
        if (unresolved == 0) return skip(task.id());
        String action = pending ? "原待支付订单可在 "+format(order.deadline().plusHours(8))+"（北京时间）前继续付款。" :
                "原未用电子票可在 "+format(order.start())+" 至 "+format(order.end())+"（北京时间）按实时票面状态入园。";
        return new Notice("闭园限制已解除",order.name()+"相关临时闭园限制已解除。"+action,"ORDER");
    }

    private static String format(LocalDateTime value) { return value.format(DISPLAY); }
    private static LocalDateTime time(ResultSet r,int column) throws SQLException {
        return r.getObject(column,LocalDateTime.class);
    }
    private Notice skip(long id) { finish(id,"SKIPPED"); return null; }
    private Notice defer(long id, LocalDateTime now) {
        jdbc.sql("UPDATE visitor_message_tasks SET next_attempt_at_utc=? WHERE id=?")
                .params(now.plusSeconds(20),id).update();
        return null;
    }
    private void finish(long id,String state) {
        jdbc.sql("UPDATE visitor_message_tasks SET state=?,last_error=NULL WHERE id=?").params(state,id).update();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void failed(long id, String reason) {
        jdbc.sql("""
                UPDATE visitor_message_tasks SET attempts=attempts+1,next_attempt_at_utc=?,last_error=?
                WHERE id=? AND state='PENDING'
                """).params(nowUtc().plusSeconds(5),reason,id).update();
    }
}
