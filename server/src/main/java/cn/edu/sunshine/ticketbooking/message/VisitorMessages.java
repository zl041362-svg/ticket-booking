package cn.edu.sunshine.ticketbooking.message;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class VisitorMessages {
    private final JdbcClient jdbc;
    private final Clock clock;
    private static final String SELECT = """
            SELECT m.id,m.message_type,m.title,m.content,m.target,m.created_at_utc,m.read_at_utc,o.order_no
            FROM visitor_messages m JOIN ticket_orders o ON o.id=m.order_id AND o.account_id=m.account_id
            WHERE m.account_id=:account
            """;

    VisitorMessages(JdbcClient jdbc, Clock clock) { this.jdbc=jdbc; this.clock=clock; }

    public record Message(String id, String type, String title, String content, String target,
                          OffsetDateTime createdAt, OffsetDateTime readAt, String orderNo) {}
    public record Page(List<Message> items, String nextCursor, long unreadCount) {}

    @Transactional(readOnly = true)
    public Page list(long account, Map<String,String> params) {
        if (!Set.of("limit","cursor").containsAll(params.keySet())) throw TicketingException.invalid("无效消息列表参数");
        String raw = params.getOrDefault("limit","20");
        if (!raw.matches("[1-9][0-9]?|100")) throw TicketingException.invalid("每页限 1 至 100 条");
        int size = Integer.parseInt(raw);
        String cursor = params.get("cursor");
        var query = jdbc.sql(SELECT + (cursor == null ? "" :
                 " AND (m.created_at_utc < :time OR (m.created_at_utc=:time AND m.id<:before))") +
                 " ORDER BY m.created_at_utc DESC,m.id DESC LIMIT :size")
                .param("account",account).param("size",size+1);
        if (cursor != null) {
            Message boundary = detail(account, cursor);
            query = query.param("time",boundary.createdAt().toLocalDateTime()).param("before",parseId(cursor));
        }
        var rows = query.query((r,i)->read(r)).list();
        String next = rows.size()>size ? rows.get(size-1).id() : null;
        long unread = jdbc.sql("SELECT COUNT(*) FROM visitor_messages WHERE account_id=? AND read_at_utc IS NULL")
                .param(account).query(Long.class).single();
        return new Page(rows.stream().limit(size).toList(),next,unread);
    }

    public Message detail(long account,String id) {
        return jdbc.sql(SELECT+" AND m.id=:id").param("account",account).param("id",parseId(id))
                .query((r,i)->read(r)).optional().orElseThrow(() -> TicketingException.notFound("消息不存在"));
    }

    @Transactional
    public Message markRead(long account,String id) {
        jdbc.sql("""
                UPDATE visitor_messages SET read_at_utc=?
                WHERE account_id=? AND id=? AND read_at_utc IS NULL
                """).params(LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC),account,parseId(id)).update();
        return detail(account,id);
    }

    private static long parseId(String value) {
        try {
            long parsed=Long.parseLong(value);
            if (parsed>0 && Long.toString(parsed).equals(value)) return parsed;
        } catch (NumberFormatException ignored) { }
        throw TicketingException.invalid("消息编号无效");
    }
    private static Message read(ResultSet r) throws SQLException {
        var created=r.getObject("created_at_utc",LocalDateTime.class);
        var read=r.getObject("read_at_utc",LocalDateTime.class);
        return new Message(Long.toString(r.getLong("id")),r.getString("message_type"),r.getString("title"),
                r.getString("content"),r.getString("target"),created.atOffset(ZoneOffset.UTC),
                read==null?null:read.atOffset(ZoneOffset.UTC),r.getString("order_no"));
    }
}
