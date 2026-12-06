package cn.edu.sunshine.ticketbooking.admin;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import cn.edu.sunshine.ticketbooking.auth.AccountService.Principal;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;

@Service
public class OperationLogService {
    private static final ZoneId TICKETING_ZONE = ZoneId.of("Asia/Shanghai");

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final Clock clock;

    public OperationLogService(JdbcClient jdbc, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    public Entry append(Principal actor, String action, String entityType, String entityRef,
                        Long attractionId, String reason, String requestId,
                        JsonNode before, JsonNode after) {
        LocalDateTime occurredAt = LocalDateTime.ofInstant(
                clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO operation_logs (
                    occurred_at_utc, actor_account_id, actor_username, actor_role, action,
                    entity_type, entity_ref, attraction_id, reason, request_id,
                    before_value, after_value
                ) VALUES (
                    :occurredAt, :actorId, :actorName, :actorRole, :action,
                    :entityType, :entityRef, :attractionId, :reason, :requestId,
                    CAST(:before AS JSON), CAST(:after AS JSON)
                )
                """)
                .param("occurredAt", occurredAt)
                .param("actorId", actor.id())
                .param("actorName", actor.username())
                .param("actorRole", actor.role().name())
                .param("action", action)
                .param("entityType", entityType)
                .param("entityRef", entityRef)
                .param("attractionId", attractionId)
                .param("reason", reason)
                .param("requestId", requestId)
                .param("before", write(before))
                .param("after", write(after))
                .update(keys, "id");
        long id = keys.getKeyAs(Number.class).longValue();
        return new Entry(id, occurredAt, actor.id(), actor.username(), actor.role().name(),
                action, entityType, entityRef, attractionId, reason, requestId, write(before), write(after));
    }

    public Optional<Entry> find(long actorAccountId, String requestId) {
        return jdbc.sql("""
                SELECT id, occurred_at_utc, actor_account_id, actor_username, actor_role, action,
                       entity_type, entity_ref, attraction_id, reason, request_id, before_value, after_value
                FROM operation_logs WHERE actor_account_id = :actorId AND request_id = :requestId
                """)
                .param("actorId", actorAccountId)
                .param("requestId", requestId)
                .query(OperationLogService::map)
                .optional();
    }

    public boolean sameContent(Entry entry, JsonNode after) {
        if (entry.afterJson() == null || after == null) {
            return entry.afterJson() == null && after == null;
        }
        try {
            return json.readTree(entry.afterJson()).equals(after);
        } catch (Exception exception) {
            throw new IllegalStateException("操作日志内容格式无效", exception);
        }
    }

    public Page search(Search search) {
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> arguments = new ArrayList<>();
        if (search.entityType() != null) {
            where.append(" AND l.entity_type = ?");
            arguments.add(search.entityType());
        }
        if (search.entityRef() != null) {
            where.append(" AND l.entity_ref = ?");
            arguments.add(search.entityRef());
        }
        if (search.actor() != null) {
            where.append(" AND l.actor_username = ?");
            arguments.add(search.actor());
        }
        if (search.from() != null) {
            where.append(" AND l.occurred_at_utc >= ?");
            arguments.add(search.from());
        }
        if (search.to() != null) {
            where.append(" AND l.occurred_at_utc < ?");
            arguments.add(search.to());
        }
        if (search.attractionCode() != null) {
            where.append(" AND EXISTS (SELECT 1 FROM attractions a WHERE a.id = l.attraction_id AND a.code = ?)");
            arguments.add(search.attractionCode());
        }

        long total = bind(jdbc.sql("SELECT COUNT(*) FROM operation_logs l" + where), arguments)
                .query(Long.class).single();
        String pageSql = """
                SELECT l.id, l.occurred_at_utc, l.actor_account_id, l.actor_username, l.actor_role,
                       l.action, l.entity_type, l.entity_ref, l.attraction_id, l.reason, l.request_id,
                       l.before_value, l.after_value
                FROM operation_logs l
                """ + where + " ORDER BY l.occurred_at_utc DESC, l.id DESC LIMIT ? OFFSET ?";
        List<Object> pageArguments = new ArrayList<>(arguments);
        pageArguments.add(search.limit());
        pageArguments.add(search.offset());
        List<Item> items = bind(jdbc.sql(pageSql), pageArguments)
                .query((row, index) -> new Item(
                        row.getLong("id"),
                        row.getObject("occurred_at_utc", LocalDateTime.class)
                                .atOffset(ZoneOffset.UTC)
                                .atZoneSameInstant(TICKETING_ZONE)
                                .toOffsetDateTime(),
                        new Actor(row.getLong("actor_account_id"), row.getString("actor_username"),
                                row.getString("actor_role")),
                        row.getString("action"), row.getString("entity_type"), row.getString("entity_ref"),
                        row.getString("reason"), row.getString("request_id"),
                        read(row.getString("before_value")), read(row.getString("after_value"))))
                .list();
        return new Page(items, total, search.limit(), search.offset());
    }

    private static JdbcClient.StatementSpec bind(JdbcClient.StatementSpec spec, List<Object> arguments) {
        JdbcClient.StatementSpec bound = spec;
        for (Object argument : arguments) {
            bound = bound.param(argument);
        }
        return bound;
    }

    private String write(JsonNode value) {
        if (value == null) {
            return null;
        }
        try {
            return json.writeValueAsString(value);
        } catch (Exception exception) {
            throw new IllegalStateException("操作日志内容无法序列化", exception);
        }
    }

    private JsonNode read(String value) {
        if (value == null) {
            return null;
        }
        try {
            return json.readTree(value);
        } catch (Exception exception) {
            throw new IllegalStateException("操作日志内容格式无效", exception);
        }
    }

    private static Entry map(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        return new Entry(row.getLong("id"),
                row.getObject("occurred_at_utc", LocalDateTime.class),
                row.getLong("actor_account_id"), row.getString("actor_username"), row.getString("actor_role"),
                row.getString("action"), row.getString("entity_type"), row.getString("entity_ref"),
                row.getObject("attraction_id", Long.class), row.getString("reason"), row.getString("request_id"),
                row.getString("before_value"), row.getString("after_value"));
    }

    public record Entry(long id, LocalDateTime occurredAtUtc, long actorAccountId, String actorUsername,
                        String actorRole, String action, String entityType, String entityRef,
                        Long attractionId, String reason, String requestId,
                        String beforeJson, String afterJson) { }

    public record Search(String entityType, String entityRef, String attractionCode, String actor,
                         LocalDateTime from, LocalDateTime to, int limit, int offset) { }

    public record Actor(long accountId, String username, String role) { }

    public record Item(long id, java.time.OffsetDateTime occurredAt, Actor actor, String action,
                       String entityType, String entityRef, String reason, String requestId,
                       JsonNode before, JsonNode after) { }

    public record Page(List<Item> items, long total, int limit, int offset) { }
}
