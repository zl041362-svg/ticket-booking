package cn.edu.sunshine.ticketbooking.catalog;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import cn.edu.sunshine.ticketbooking.admin.OperationLogService;
import cn.edu.sunshine.ticketbooking.admin.OperationLogService.Entry;
import cn.edu.sunshine.ticketbooking.api.TicketingException;
import cn.edu.sunshine.ticketbooking.auth.AccountService;
import cn.edu.sunshine.ticketbooking.auth.AccountService.Principal;
import cn.edu.sunshine.ticketbooking.catalog.SessionQuotaCommands.Adjustment;
import cn.edu.sunshine.ticketbooking.catalog.SessionQuotaCommands.AdjustmentResult;
import cn.edu.sunshine.ticketbooking.catalog.SessionQuotaCommands.NewSession;
import cn.edu.sunshine.ticketbooking.order.RefundPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class AdminCatalogService {
    private static final ZoneId TICKETING_ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter AUDIT_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX");

    private final JdbcClient jdbc;
    private final SessionQuotaCommands quota;
    private final AttractionCatalog catalog;
    private final OperationLogService logs;
    private final ObjectMapper json;
    private final PlatformTransactionManager transactions;
    private final Restrictions restrictions;
    private final cn.edu.sunshine.ticketbooking.report.ReportWriteGate gate;

    AdminCatalogService(JdbcClient jdbc, SessionQuotaCommands quota, AttractionCatalog catalog,
                        OperationLogService logs, ObjectMapper json,
                        PlatformTransactionManager transactions, Restrictions restrictions,
                        cn.edu.sunshine.ticketbooking.report.ReportWriteGate gate) {
        this.restrictions = restrictions;
        this.gate = gate;
        this.jdbc = jdbc;
        this.quota = quota;
        this.catalog = catalog;
        this.logs = logs;
        this.json = json;
        this.transactions = transactions;
    }

    @Transactional
    public AttractionView createAttraction(Principal admin, String requestId, String code,
                                           AttractionInput input) {
        requireRequestId(requestId);
        requireRequest(code);
        String name = requireText(input.name(), 120, "景点名称");
        String region = optionalText(input.region(), 120, "地区");
        String description = optionalText(input.description(), 1500, "介绍");
        String openingHours = requireText(input.openingHours(), 255, "开放时间");
        String notice = optionalText(input.notice(), 1000, "公告");
        String refundRule = optionalText(input.refundRule(), 255, "退票条件");
        ObjectNode content = attractionJson(name, region, description, openingHours, notice, refundRule);
        ObjectNode after = attractionSnapshot(code, content, List.of());

        Optional<Entry> prior = logs.find(admin.id(), requestId);
        if (prior.isPresent()) {
            Entry entry = prior.get();
            if (!"ATTRACTION_CREATED".equals(entry.action()) || !code.equals(entry.entityRef())
                    || !sameAttractionContent(entry, code, content)) {
                throw TicketingException.conflict("REQUEST_CONFLICT", "该请求标识已用于其他操作");
            }
            return attractionView(entry.afterJson(), true);
        }
        boolean exists = jdbc.sql("SELECT 1 FROM attractions WHERE code = :code")
                .param("code", code).query(Integer.class).optional().isPresent();
        if (exists) {
            throw TicketingException.conflict("ATTRACTION_CODE_TAKEN", "景点编号已被使用");
        }
        jdbc.sql("""
                INSERT INTO attractions (code, name, region, description, opening_hours, notice, refund_rule)
                VALUES (:code, :name, :region, :description, :openingHours, :notice, :refundRule)
                """).param("code", code).param("name", name).param("region", region)
                .param("description", description).param("openingHours", openingHours)
                .param("notice", notice).param("refundRule", refundRule).update();
        long id = jdbc.sql("SELECT id FROM attractions WHERE code = :code")
                .param("code", code).query(Long.class).single();
        Entry entry = append(admin, "ATTRACTION_CREATED", "ATTRACTION", code, id, null, requestId, null, after);
        return attractionView(entry.afterJson(), false);
    }

    @Transactional
    public AttractionView updateAttraction(Principal admin, String code, String requestId,
                                           AttractionInput input) {
        requireRequest(code);
        requireRequestId(requestId);
        String name = requireText(input.name(), 120, "景点名称");
        String region = optionalText(input.region(), 120, "地区");
        String description = optionalText(input.description(), 1500, "介绍");
        String openingHours = requireText(input.openingHours(), 255, "开放时间");
        String notice = optionalText(input.notice(), 1000, "公告");
        String refundRule = optionalText(input.refundRule(), 255, "退票条件");
        ObjectNode content = attractionJson(name, region, description, openingHours, notice, refundRule);

        Optional<Entry> prior = logs.find(admin.id(), requestId);
        if (prior.isPresent()) {
            Entry entry = prior.get();
            if (!"ATTRACTION_UPDATED".equals(entry.action()) || !code.equals(entry.entityRef())
                    || !sameAttractionContent(entry, code, content)) {
                throw TicketingException.conflict("REQUEST_CONFLICT", "该请求标识已用于其他操作");
            }
            return attractionView(entry.afterJson(), true);
        }

        var current = jdbc.sql("""
                SELECT id, name, region, description, opening_hours, notice, refund_rule
                FROM attractions WHERE code = :code FOR UPDATE
                """).param("code", code)
                .query((row, index) -> new LockedAttraction(
                        row.getLong("id"), row.getString("name"), row.getString("region"),
                        row.getString("description"), row.getString("opening_hours"),
                        row.getString("notice"), row.getString("refund_rule")))
                .optional()
                .orElseThrow(() -> TicketingException.notFound("景点不存在"));
        ObjectNode before = attractionJson(current.name(), current.region(), current.description(),
                current.openingHours(), current.notice(), current.refundRule());
        jdbc.sql("""
                UPDATE attractions
                SET name = :name, region = :region, description = :description,
                    opening_hours = :openingHours, notice = :notice, refund_rule = :refundRule
                WHERE id = :id
                """)
                .param("name", name).param("region", region).param("description", description)
                .param("openingHours", openingHours).param("notice", notice).param("refundRule", refundRule)
                .param("id", current.id()).update();
        ObjectNode after = attractionSnapshot(catalog.get(code));
        Entry entry = append(admin, "ATTRACTION_UPDATED", "ATTRACTION", code, current.id(), null,
                requestId, before, after);
        return attractionView(entry.afterJson(), false);
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public SessionView createSession(Principal admin, String requestId, String code, String attractionCode,
                                     OffsetDateTime startsAt, OffsetDateTime endsAt, OffsetDateTime cutoffAt,
                                     int capacity, String reason) {
        return createSession(admin, requestId, code, attractionCode, startsAt, endsAt, cutoffAt,
                capacity, reason, List.of());
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public SessionView createSession(Principal admin, String requestId, String code, String attractionCode,
                                     OffsetDateTime startsAt, OffsetDateTime endsAt, OffsetDateTime cutoffAt,
                                     int capacity, String reason, List<InitialTicketType> initialTypes) {
        gate.enterWriter();
        requireRequestId(requestId);
        if (!VisitSessionCode.isValid(code)) {
            throw TicketingException.invalid("场次编号格式无效");
        }
        requireText(reason, 255, "建场原因");
        if (capacity < 0) {
            throw TicketingException.invalid("票额上限不能为负");
        }
        if (!VisitSessionCode.isValid(attractionCode)) {
            throw TicketingException.invalid("景点编号格式无效");
        }
        LocalDateTime starts = beijingLocal(startsAt);
        LocalDateTime ends = beijingLocal(endsAt);
        LocalDateTime cutoff = beijingLocal(cutoffAt);
        if (cutoff.isAfter(starts) || !starts.isBefore(ends)) {
            throw TicketingException.invalid("场次时间须满足售票截止不晚于开始、开始早于结束");
        }
        List<TicketTypeCatalog.TicketType> tickets = initialTicketTypes(initialTypes);
        ObjectNode after = sessionJson(code, attractionCode, startsAt, endsAt, cutoffAt, capacity);
        if (!tickets.isEmpty()) after.set("ticketTypes", json.valueToTree(tickets));

        Optional<Entry> prior = logs.find(admin.id(), requestId);
        if (prior.isPresent()) {
            Entry entry = prior.get();
            if (!"SESSION_CREATED".equals(entry.action()) || !code.equals(entry.entityRef())
                    || !Objects.equals(entry.reason(), reason) || !logs.sameContent(entry, after)) {
                throw TicketingException.conflict("REQUEST_CONFLICT", "该请求标识已用于其他操作");
            }
            return sessionView(entry.afterJson(), entry.occurredAtUtc(), true);
        }
        boolean codeExists = jdbc.sql("SELECT 1 FROM visit_sessions WHERE code = :code")
                .param("code", code).query(Integer.class).optional().isPresent();
        if (codeExists) {
            throw sessionCodeTaken();
        }

        Long attractionId = jdbc.sql("SELECT id FROM attractions WHERE code = :code")
                .param("code", attractionCode).query(Long.class).optional().orElse(null);
        if (attractionId == null) {
            throw TicketingException.notFound("景点不存在");
        }
        restrictions.lock(attractionId, starts, ends, true).checkSale(false);
        if (sessionSlotExists(attractionId, starts, ends)) {
            throw sessionSlotTaken();
        }
        try {
            quota.create(new NewSession(code, attractionId, starts, ends, cutoff, capacity,
                    "account:" + admin.id()), reason);
        } catch (DuplicateKeyException exception) {
            String constraint = constraintName(exception);
            if (constraint == null) {
                SessionConflict conflict = lookupSessionConflict(code, attractionId, starts, ends);
                constraint = conflict.code() ? "code" : conflict.slot() ? "slot" : null;
            }
            if ("code".equals(constraint)) {
                throw sessionCodeTaken();
            }
            if ("slot".equals(constraint)) {
                throw sessionSlotTaken();
            }
            throw exception;
        }
        if (!tickets.isEmpty()) {
            long sessionId = lockSession(code).id();
            for (TicketTypeCatalog.TicketType ticket : tickets) {
                insertTicketType(sessionId, ticket.code(), ticket.name(), ticket.unitPriceFen(),
                        ticket.refundRule(), ticket.refundPolicyCode());
            }
        }
        Entry entry = append(admin, "SESSION_CREATED", "VISIT_SESSION", code, attractionId, reason,
                requestId, null, after);
        return sessionView(entry.afterJson(), entry.occurredAtUtc(), false);
    }

    @Transactional
    public AdjustmentView adjust(Principal admin, String sessionCode, String requestId,
                                 int newCapacity, String reason) {
        requireRequestId(requestId);
        if (!VisitSessionCode.isValid(sessionCode)) {
            throw TicketingException.invalid("场次编号格式无效");
        }
        requireReason(reason);
        if (newCapacity < 0) {
            throw TicketingException.invalid("票额上限不能为负");
        }
        Adjustment command = new Adjustment(sessionCode, requestId, "account:" + admin.id(), reason, newCapacity);
        Optional<Entry> prior = logs.find(admin.id(), requestId);
        if (prior.isPresent()) {
            Entry entry = prior.get();
            if (!"SESSION_QUOTA_ADJUSTED".equals(entry.action()) || !sessionCode.equals(entry.entityRef())) {
                throw TicketingException.conflict("REQUEST_CONFLICT", "该请求标识已用于其他操作");
            }
            AdjustmentResult replay = quota.adjustDetailed(command);
            if (!replay.replayed()) {
                throw new IllegalStateException("调额事件与操作日志不一致");
            }
            return adjustmentView(command, replay, admin);
        }
        AdjustmentResult result = quota.adjustDetailed(command);
        if (!result.replayed()) {
            Long attractionId = jdbc.sql("""
                    SELECT s.attraction_id FROM visit_sessions s WHERE s.code = :code
                    """).param("code", sessionCode).query(Long.class).single();
            append(admin, "SESSION_QUOTA_ADJUSTED", "VISIT_SESSION", sessionCode, attractionId, reason,
                    requestId, quotaJson(result.before()), quotaJson(result.after()));
        }
        return adjustmentView(command, result, admin);
    }

    @Transactional
    public TicketTypeCreated createTicketType(Principal admin, String sessionCode, String requestId,
                                              String code, String name, int unitPriceFen, String refundRule, String policy) {
        requireRequestId(requestId);
        if (!VisitSessionCode.isValid(code)) {
            throw TicketingException.invalid("票种编号格式无效");
        }
        String typeName = requireText(name, 80, "票种名称");
        if (unitPriceFen < 0) {
            throw TicketingException.invalid("票价不能为负");
        }
        String rule = policyRule(policy, refundRule);
        String entityRef = sessionCode + "/" + code;
        ObjectNode after = ticketTypeJson(code, typeName, unitPriceFen, rule);
        if (policy != null) after.put("refundPolicyCode", policy);

        Optional<Entry> prior = logs.find(admin.id(), requestId);
        if (prior.isPresent()) {
            Entry entry = prior.get();
            if (!"TICKET_TYPE_CREATED".equals(entry.action()) || !entityRef.equals(entry.entityRef())
                    || !logs.sameContent(entry, after)) {
                throw TicketingException.conflict("REQUEST_CONFLICT", "该请求标识已用于其他操作");
            }
            JsonNode saved = read(entry.afterJson());
            return new TicketTypeCreated(sessionCode, saved.path("code").asText(),
                    saved.path("name").asText(), saved.path("unitPriceFen").asInt(),
                    saved.path("refundRule").asText(), saved.path("refundPolicyCode").asText(RefundPolicy.FULL_REFUND_BEFORE_START),
                    beijing(entry.occurredAtUtc()), true);
        }

        LockedSession session = lockSession(sessionCode);
        boolean exists = jdbc.sql("""
                SELECT 1 FROM session_ticket_types WHERE session_id = :sessionId AND code = :code
                """).param("sessionId", session.id()).param("code", code)
                .query(Integer.class).optional().isPresent();
        if (exists) {
            throw TicketingException.conflict("TICKET_TYPE_CODE_TAKEN", "该场次已存在此票种编号");
        }
        insertTicketType(session.id(), code, typeName, unitPriceFen, rule,
                policy == null ? RefundPolicy.FULL_REFUND_BEFORE_START : policy);
        Entry entry = append(admin, "TICKET_TYPE_CREATED", "TICKET_TYPE", entityRef, session.attractionId(),
                null, requestId, null, after);
        return new TicketTypeCreated(sessionCode, code, typeName, unitPriceFen, rule,
                policy == null ? RefundPolicy.FULL_REFUND_BEFORE_START : policy, beijing(entry.occurredAtUtc()), false);
    }

    @Transactional
    public TicketTypeUpdated updateTicketType(Principal admin, String sessionCode, String requestId,
                                              String code, String name, int unitPriceFen, String refundRule, String policy) {
        requireRequestId(requestId);
        String typeName = requireText(name, 80, "票种名称");
        if (unitPriceFen < 0) {
            throw TicketingException.invalid("票价不能为负");
        }
        String rule = policyRule(policy, refundRule);
        String entityRef = sessionCode + "/" + code;
        ObjectNode after = ticketTypeJson(code, typeName, unitPriceFen, rule);
        if (policy != null) after.put("refundPolicyCode", policy);

        Optional<Entry> prior = logs.find(admin.id(), requestId);
        if (prior.isPresent()) {
            Entry entry = prior.get();
            if (!"TICKET_TYPE_UPDATED".equals(entry.action()) || !entityRef.equals(entry.entityRef())
                    || !logs.sameContent(entry, after)) {
                throw TicketingException.conflict("REQUEST_CONFLICT", "该请求标识已用于其他操作");
            }
            JsonNode saved = read(entry.afterJson());
            return new TicketTypeUpdated(sessionCode, saved.path("code").asText(),
                    saved.path("name").asText(), saved.path("unitPriceFen").asInt(),
                    saved.path("refundRule").asText(), saved.path("refundPolicyCode").asText(RefundPolicy.FULL_REFUND_BEFORE_START),
                    beijing(entry.occurredAtUtc()), true);
        }

        LockedSession session = lockSession(sessionCode);
        TicketTypeRow current = jdbc.sql("""
                SELECT code, name, unit_price_fen, refund_rule, refund_policy_code
                FROM session_ticket_types WHERE session_id = :sessionId AND code = :code FOR UPDATE
                """).param("sessionId", session.id()).param("code", code)
                .query((row, index) -> new TicketTypeRow(row.getString("code"), row.getString("name"),
                        row.getInt("unit_price_fen"), row.getString("refund_rule"), row.getString("refund_policy_code")))
                .optional()
                .orElseThrow(() -> TicketingException.notFound("该场次没有此票种"));
        ObjectNode before = ticketTypeJson(current.code(), current.name(), current.unitPriceFen(), current.refundRule());
        before.put("refundPolicyCode", current.policy());
        if (policy == null && !RefundPolicy.isRefundable(current.policy())) {
            throw TicketingException.invalid("请明确选择退票策略");
        }
        jdbc.sql("""
                UPDATE session_ticket_types SET name = :name, unit_price_fen = :price, refund_rule = :rule, refund_policy_code = :policy
                WHERE session_id = :sessionId AND code = :code
                """).param("name", typeName).param("price", unitPriceFen).param("rule", rule)
                .param("policy", policy == null ? current.policy() : policy).param("sessionId", session.id()).param("code", code).update();
        Entry entry = append(admin, "TICKET_TYPE_UPDATED", "TICKET_TYPE", entityRef, session.attractionId(),
                null, requestId, before, after);
        return new TicketTypeUpdated(sessionCode, code, typeName, unitPriceFen, rule,
                policy == null ? RefundPolicy.FULL_REFUND_BEFORE_START : policy, beijing(entry.occurredAtUtc()), false);
    }

    @Transactional
    public RefundPolicyUpdated updateRefundPolicy(Principal admin, String sessionCode, String requestId,
                                                  String ticketTypeCode, String code) {
        requireRequestId(requestId);
        String normalized = code == null ? "" : code.trim();
        if (!RefundPolicy.FULL_REFUND_BEFORE_START.equals(normalized)
                && !RefundPolicy.NO_REFUND.equals(normalized)) {
            throw TicketingException.invalid("退票策略代码无效");
        }
        String entityRef = sessionCode + "/" + ticketTypeCode;
        ObjectNode after = json.createObjectNode()
                .put("sessionCode", sessionCode)
                .put("ticketTypeCode", ticketTypeCode)
                .put("code", normalized);

        Optional<Entry> prior = logs.find(admin.id(), requestId);
        if (prior.isPresent()) {
            Entry entry = prior.get();
            if (!"TICKET_TYPE_REFUND_POLICY_UPDATED".equals(entry.action()) || !entityRef.equals(entry.entityRef())
                    || !logs.sameContent(entry, after)) {
                throw TicketingException.conflict("REQUEST_CONFLICT", "该请求标识已用于其他操作");
            }
            JsonNode saved = read(entry.afterJson());
            return new RefundPolicyUpdated(sessionCode, saved.path("ticketTypeCode").asText(),
                    saved.path("code").asText(), beijing(entry.occurredAtUtc()), true);
        }

        LockedSession session = lockSession(sessionCode);
        String current = jdbc.sql("""
                SELECT refund_policy_code FROM session_ticket_types
                WHERE session_id = :sessionId AND code = :code FOR UPDATE
                """).param("sessionId", session.id()).param("code", ticketTypeCode)
                .query(String.class).optional()
                .orElseThrow(() -> TicketingException.notFound("该场次没有此票种"));
        ObjectNode before = json.createObjectNode().put("code", current);
        jdbc.sql("""
                UPDATE session_ticket_types SET refund_policy_code = :code, refund_rule = :rule
                WHERE session_id = :sessionId AND code = :ticketTypeCode
                """).param("code", normalized).param("rule", policyRule(normalized, null)).param("sessionId", session.id())
                .param("ticketTypeCode", ticketTypeCode).update();
        Entry entry = append(admin, "TICKET_TYPE_REFUND_POLICY_UPDATED", "TICKET_TYPE", entityRef,
                session.attractionId(), null, requestId, before, after);
        return new RefundPolicyUpdated(sessionCode, ticketTypeCode, normalized,
                beijing(entry.occurredAtUtc()), false);
    }

    private List<TicketTypeCatalog.TicketType> initialTicketTypes(List<InitialTicketType> inputs) {
        List<TicketTypeCatalog.TicketType> tickets = new ArrayList<>();
        Set<String> codes = new HashSet<>();
        for (InitialTicketType input : inputs) {
            if (!VisitSessionCode.isValid(input.code())) throw TicketingException.invalid("票种编号格式无效");
            if (!codes.add(input.code())) throw TicketingException.invalid("初始票种编号不能重复");
            String name = requireText(input.name(), 80, "票种名称");
            if (input.unitPriceFen() < 0) throw TicketingException.invalid("票价不能为负");
            String rule = policyRule(input.refundPolicyCode(), null);
            tickets.add(new TicketTypeCatalog.TicketType(input.code(), name, input.unitPriceFen(), rule,
                    input.refundPolicyCode()));
        }
        return List.copyOf(tickets);
    }

    private void insertTicketType(long sessionId, String code, String name, int price, String rule, String policy) {
        jdbc.sql("""
                INSERT INTO session_ticket_types (session_id, code, name, unit_price_fen, refund_rule, refund_policy_code)
                VALUES (:sessionId, :code, :name, :price, :rule, :policy)
                """).param("sessionId", sessionId).param("code", code).param("name", name)
                .param("price", price).param("rule", rule).param("policy", policy).update();
    }

    private SessionView sessionView(String snapshotJson, LocalDateTime createdAtUtc, boolean replayed) {
        JsonNode node = read(snapshotJson);
        List<TicketTypeCatalog.TicketType> tickets = new ArrayList<>();
        for (JsonNode ticket : node.path("ticketTypes")) {
            tickets.add(new TicketTypeCatalog.TicketType(ticket.path("code").asText(), ticket.path("name").asText(),
                    ticket.path("unitPriceFen").asInt(), ticket.path("refundRule").asText(),
                    ticket.path("refundPolicyCode").asText()));
        }
        VisitSession.Quota quota = new VisitSession.Quota(
                node.path("quota").path("capacity").asInt(),
                node.path("quota").path("available").asInt(),
                node.path("quota").path("reserved").asInt(),
                node.path("quota").path("sold").asInt());
        return new SessionView(node.path("sessionCode").asText(), node.path("attractionCode").asText(),
                OffsetDateTime.parse(node.path("startsAt").asText()),
                OffsetDateTime.parse(node.path("endsAt").asText()),
                OffsetDateTime.parse(node.path("salesCutoffAt").asText()),
                quota, beijing(createdAtUtc), List.copyOf(tickets), replayed);
    }

    private boolean sessionSlotExists(long attractionId, LocalDateTime starts, LocalDateTime ends) {
        return jdbc.sql("""
                SELECT 1 FROM visit_sessions
                WHERE attraction_id = :attractionId AND starts_at < :ends AND ends_at > :starts LIMIT 1
                """).param("attractionId", attractionId).param("starts", starts).param("ends", ends)
                .query(Integer.class).optional().isPresent();
    }

    private SessionConflict lookupSessionConflict(String code, long attractionId,
                                                  LocalDateTime starts, LocalDateTime ends) {
        TransactionTemplate template = new TransactionTemplate(transactions);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        template.setReadOnly(true);
        SessionConflict conflict = template.execute(status -> new SessionConflict(
                jdbc.sql("SELECT 1 FROM visit_sessions WHERE code = :code")
                        .param("code", code).query(Integer.class).optional().isPresent(),
                sessionSlotExists(attractionId, starts, ends)));
        return conflict == null ? new SessionConflict(false, false) : conflict;
    }

    private static String constraintName(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            String message = current.getMessage();
            if (message == null) {
                continue;
            }
            if (message.contains("uk_visit_sessions_code")) {
                return "code";
            }
            if (message.contains("uk_visit_sessions_slot")) {
                return "slot";
            }
        }
        return null;
    }

    private static TicketingException sessionCodeTaken() {
        return TicketingException.conflict("SESSION_CODE_TAKEN", "场次编号已被使用");
    }

    private static TicketingException sessionSlotTaken() {
        return TicketingException.conflict("SESSION_SLOT_TAKEN", "该景点在同一时段已有场次");
    }

    private LockedSession lockSession(String sessionCode) {
        if (!VisitSessionCode.isValid(sessionCode)) {
            throw TicketingException.invalid("场次编号格式无效");
        }
        return jdbc.sql("""
                SELECT id, attraction_id FROM visit_sessions WHERE code = :code FOR UPDATE
                """).param("code", sessionCode)
                .query((row, index) -> new LockedSession(row.getLong("id"), row.getLong("attraction_id")))
                .optional().orElseThrow(() -> TicketingException.notFound("场次不存在"));
    }

    private AdjustmentView adjustmentView(Adjustment command, AdjustmentResult result, Principal admin) {
        return new AdjustmentView(command.sessionCode(), command.commandId(),
                result.before().capacity(), result.after().capacity(),
                result.after().capacity() - result.before().capacity(),
                beijing(result.adjustedAtUtc()), quota(result.after()),
                new Operator(admin.id(), admin.username()), result.replayed());
    }

    private Entry append(Principal admin, String action, String entityType, String entityRef, Long attractionId,
                         String reason, String requestId, ObjectNode before, ObjectNode after) {
        try {
            return logs.append(admin, action, entityType, entityRef, attractionId, reason, requestId, before, after);
        } catch (DuplicateKeyException exception) {
            throw TicketingException.conflict("REQUEST_CONFLICT", "该请求标识已用于其他操作");
        }
    }

    private ObjectNode attractionJson(String name, String region, String description, String openingHours,
                                      String notice, String refundRule) {
        ObjectNode node = json.createObjectNode();
        node.put("name", name);
        node.put("region", region);
        node.put("description", description);
        node.put("openingHours", openingHours);
        node.put("notice", notice);
        node.put("refundRule", refundRule);
        return node;
    }

    private ObjectNode sessionJson(String code, String attractionCode, OffsetDateTime startsAt,
                                   OffsetDateTime endsAt, OffsetDateTime cutoffAt, int capacity) {
        ObjectNode node = json.createObjectNode();
        node.put("sessionCode", code);
        node.put("attractionCode", attractionCode);
        node.put("startsAt", startsAt.format(AUDIT_TIME));
        node.put("endsAt", endsAt.format(AUDIT_TIME));
        node.put("salesCutoffAt", cutoffAt.format(AUDIT_TIME));
        ObjectNode quota = node.putObject("quota");
        quota.put("capacity", capacity);
        quota.put("available", capacity);
        quota.put("reserved", 0);
        quota.put("sold", 0);
        return node;
    }

    private ObjectNode attractionSnapshot(AttractionCatalog.Attraction value) {
        return attractionSnapshot(value.code(), attractionJson(value.name(), value.region(),
                value.description(), value.openingHours(), value.notice(), value.refundRule()), value.sessions());
    }

    private ObjectNode attractionSnapshot(String code, ObjectNode content, List<AttractionCatalog.Session> sessions) {
        ObjectNode node = json.createObjectNode();
        node.put("code", code);
        node.setAll(content);
        ArrayNode array = node.putArray("sessions");
        for (AttractionCatalog.Session session : sessions) {
            ObjectNode item = array.addObject();
            item.put("sessionCode", session.sessionCode());
            item.put("startsAt", session.startsAt().format(AUDIT_TIME));
            item.put("endsAt", session.endsAt().format(AUDIT_TIME));
            item.put("salesCutoffAt", session.salesCutoffAt().format(AUDIT_TIME));
            ObjectNode quota = item.putObject("quota");
            quota.put("capacity", session.quota().capacity());
            quota.put("available", session.quota().available());
            quota.put("reserved", session.quota().reserved());
            quota.put("sold", session.quota().sold());
        }
        return node;
    }

    private boolean sameAttractionContent(Entry entry, String code, ObjectNode content) {
        JsonNode saved = read(entry.afterJson());
        if (saved == null || !code.equals(saved.path("code").asText())) {
            return false;
        }
        for (String field : List.of("name", "region", "description", "openingHours", "notice", "refundRule")) {
            if (!saved.path(field).asText().equals(content.path(field).asText())) {
                return false;
            }
        }
        return true;
    }

    private AttractionView attractionView(String snapshotJson, boolean replayed) {
        JsonNode node = read(snapshotJson);
        List<AttractionCatalog.Session> sessions = new ArrayList<>();
        for (JsonNode item : node.path("sessions")) {
            sessions.add(new AttractionCatalog.Session(
                    item.path("sessionCode").asText(),
                    OffsetDateTime.parse(item.path("startsAt").asText()),
                    OffsetDateTime.parse(item.path("endsAt").asText()),
                    OffsetDateTime.parse(item.path("salesCutoffAt").asText()),
                    new VisitSession.Quota(item.path("quota").path("capacity").asInt(),
                            item.path("quota").path("available").asInt(),
                            item.path("quota").path("reserved").asInt(),
                            item.path("quota").path("sold").asInt())));
        }
        return new AttractionView(node.path("code").asText(), node.path("name").asText(),
                node.path("region").asText(), node.path("openingHours").asText(),
                node.path("description").asText(), node.path("notice").asText(),
                node.path("refundRule").asText(), List.copyOf(sessions), replayed);
    }

    private JsonNode read(String value) {
        if (value == null) {
            throw new IllegalStateException("操作日志缺少结果快照");
        }
        try {
            return json.readTree(value);
        } catch (Exception exception) {
            throw new IllegalStateException("操作日志结果快照格式无效", exception);
        }
    }

    private ObjectNode quotaJson(SessionQuota value) {
        ObjectNode node = json.createObjectNode();
        node.put("capacity", value.capacity());
        node.put("reserved", value.reservedCount());
        node.put("sold", value.soldCount());
        node.put("available", value.available());
        return node;
    }

    private static String policyRule(String policy, String legacy) {
        if (RefundPolicy.NO_REFUND.equals(policy)) return "不可退";
        if (RefundPolicy.FULL_REFUND_BEFORE_START.equals(policy)) return "开场前且全部未核销可整单全额退";
        if (policy == null && ("场次开始前且整单未核销，可申请整单退票。".equals(legacy)
                || "场次开始前且整单未核销，可申请整单退票".equals(legacy)
                || "场次开始前且整单未核销时可退票".equals(legacy))) return legacy;
        throw TicketingException.invalid("请明确选择退票策略");
    }

    private ObjectNode ticketTypeJson(String code, String name, int unitPriceFen, String refundRule) {
        ObjectNode node = json.createObjectNode();
        node.put("code", code);
        node.put("name", name);
        node.put("unitPriceFen", unitPriceFen);
        node.put("refundRule", refundRule);
        return node;
    }

    private static VisitSession.Quota quota(SessionQuota value) {
        return new VisitSession.Quota(value.capacity(), value.available(), value.reservedCount(), value.soldCount());
    }

    private static LocalDateTime beijingLocal(OffsetDateTime value) {
        if (value == null) {
            throw TicketingException.invalid("场次时间必须为带偏移量的时间");
        }
        return value.atZoneSameInstant(TICKETING_ZONE).toLocalDateTime();
    }

    private static OffsetDateTime beijing(LocalDateTime utc) {
        return utc.atOffset(ZoneOffset.UTC).atZoneSameInstant(TICKETING_ZONE).toOffsetDateTime();
    }

    private static void requireRequest(String code) {
        if (!VisitSessionCode.isValid(code)) {
            throw TicketingException.invalid("景点编号格式无效");
        }
    }

    private static void requireRequestId(String requestId) {
        if (requestId == null || !requestId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw TicketingException.invalid("请求标识格式无效");
        }
    }

    private static void requireReason(String reason) {
        requireText(reason, 255, "调额原因");
    }

    private static String requireText(String value, int limit, String label) {
        if (value == null || value.isBlank()) {
            throw TicketingException.invalid(label + "不能为空");
        }
        if (value.codePointCount(0, value.length()) > limit) {
            throw TicketingException.invalid(label + "长度不能超过 " + limit);
        }
        return value;
    }

    private static String optionalText(String value, int limit, String label) {
        if (value == null) {
            throw TicketingException.invalid(label + "不能为空");
        }
        if (value.codePointCount(0, value.length()) > limit) {
            throw TicketingException.invalid(label + "长度不能超过 " + limit);
        }
        return value;
    }

    public record AttractionInput(String name, String region, String description, String openingHours,
                                  String notice, String refundRule) { }

    public record AttractionView(String code, String name, String region, String openingHours,
                                 String description, String notice, String refundRule,
                                 List<AttractionCatalog.Session> sessions, boolean replayed) { }

    public record SessionView(String sessionCode, String attractionCode, OffsetDateTime startsAt,
                              OffsetDateTime endsAt, OffsetDateTime salesCutoffAt, VisitSession.Quota quota,
                              OffsetDateTime createdAt, List<TicketTypeCatalog.TicketType> ticketTypes, boolean replayed) { }

    public record InitialTicketType(String code, String name, int unitPriceFen, String refundPolicyCode) { }

    public record AdjustmentView(String sessionCode, String requestId, int capacityBefore, int capacityAfter,
                                 int delta, OffsetDateTime adjustedAt, VisitSession.Quota quotaAfter,
                                 Operator operator, boolean replayed) { }

    public record Operator(long accountId, String username) { }

    public record TicketTypeCreated(String sessionCode, String code, String name, int unitPriceFen,
                                    String refundRule, String refundPolicyCode, OffsetDateTime createdAt, boolean replayed) { }

    public record TicketTypeUpdated(String sessionCode, String code, String name, int unitPriceFen,
                                    String refundRule, String refundPolicyCode, OffsetDateTime updatedAt, boolean replayed) { }

    public record RefundPolicyUpdated(String sessionCode, String ticketTypeCode, String code,
                                      OffsetDateTime updatedAt, boolean replayed) { }

    private record LockedAttraction(long id, String name, String region, String description,
                                    String openingHours, String notice, String refundRule) { }

    private record LockedSession(long id, long attractionId) { }

    private record SessionConflict(boolean code, boolean slot) { }

    private record TicketTypeRow(String code, String name, int unitPriceFen, String refundRule, String policy) { }
}
