package cn.edu.sunshine.ticketbooking.auth;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

import cn.edu.sunshine.ticketbooking.admin.OperationLogService;
import cn.edu.sunshine.ticketbooking.admin.OperationLogService.Entry;
import cn.edu.sunshine.ticketbooking.api.TicketingException;
import cn.edu.sunshine.ticketbooking.catalog.VisitSessionCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CheckerAccountService {
    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final ZoneId TICKETING_ZONE = ZoneId.of("Asia/Shanghai");

    private final JdbcClient jdbc;
    private final AccountService accounts;
    private final OperationLogService logs;
    private final ObjectMapper json;
    private final Clock clock;

    CheckerAccountService(JdbcClient jdbc, AccountService accounts, OperationLogService logs,
                          ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.logs = logs;
        this.json = json;
        this.clock = clock;
    }

    @Transactional
    public Created create(AccountService.Principal admin, String requestId, String username,
                          String password, List<String> attractionCodes) {
        requireRequestId(requestId);
        String name = AccountService.normalizedUsername(username);
        if (password == null) {
            throw TicketingException.invalid("密码长度为 8 至 128 个字符");
        }
        AccountService.validatePassword(password);
        List<String> codes = sortedCodes(attractionCodes);
        Map<String, Long> attractions = attractionIds(codes);
        JsonNode after = afterChecker(name, codes);

        Optional<Entry> prior = logs.find(admin.id(), requestId);
        if (prior.isPresent()) {
            Entry entry = prior.get();
            if (!"CHECKER_CREATED".equals(entry.action()) || !name.equals(entry.entityRef())
                    || !logs.sameContent(entry, after)) {
                throw TicketingException.conflict("REQUEST_CONFLICT", "该请求标识已用于其他操作");
            }
            String hash = jdbc.sql("SELECT password_hash FROM accounts WHERE username = :username")
                    .param("username", name).query(String.class).optional().orElse(null);
            if (!PasswordHashes.matches(password, hash)) {
                throw TicketingException.conflict("REQUEST_CONFLICT", "该请求标识已用于其他操作");
            }
            JsonNode saved = readJson(entry.afterJson());
            return new Created(saved.path("username").asText(), saved.path("role").asText(),
                    codesFrom(saved), beijing(entry.occurredAtUtc()), true);
        }

        boolean exists = jdbc.sql("SELECT 1 FROM accounts WHERE username = :username")
                .param("username", name).query(Integer.class).optional().isPresent();
        if (exists) {
            throw TicketingException.conflict("USERNAME_TAKEN", "用户名已被使用");
        }

        AccountService.CheckerAccount account = accounts.createChecker(name, password);
        LocalDateTime now = nowUtc();
        for (String code : codes) {
            jdbc.sql("""
                    INSERT INTO attraction_checker_grants (
                        account_id, attraction_id, granted_by_account_id, granted_at_utc
                    ) VALUES (:accountId, :attractionId, :grantor, :grantedAt)
                    """)
                    .param("accountId", account.id())
                    .param("attractionId", attractions.get(code))
                    .param("grantor", admin.id())
                    .param("grantedAt", now)
                    .update();
        }
        Entry entry = append(admin, "CHECKER_CREATED", "CHECKER_ACCOUNT", name, requestId, after);
        return new Created(name, "CHECKER", codes, beijing(entry.occurredAtUtc()), false);
    }

    @Transactional
    public Replaced replaceGrants(AccountService.Principal admin, String username, String requestId,
                                  List<String> attractionCodes, String reason) {
        requireRequestId(requestId);
        if (reason != null && (reason.isBlank() || reason.length() > 255)) {
            throw TicketingException.invalid("原因不能为空且长度不能超过 255");
        }
        String name = AccountService.normalizedUsername(username);
        var account = jdbc.sql("SELECT id, role FROM accounts WHERE username = :username FOR UPDATE")
                .param("username", name)
                .query((row, index) -> new AccountRow(row.getLong("id"), row.getString("role")))
                .optional()
                .orElseThrow(() -> TicketingException.notFound("核销员不存在"));
        if (!"CHECKER".equals(account.role())) {
            throw TicketingException.conflict("ACCOUNT_NOT_CHECKER", "该账号不是核销员");
        }

        List<String> codes = sortedCodes(attractionCodes);
        Map<String, Long> attractions = attractionIds(codes);
        JsonNode after = afterCodes(codes);

        Optional<Entry> prior = logs.find(admin.id(), requestId);
        if (prior.isPresent()) {
            Entry entry = prior.get();
            if (!"CHECKER_GRANTS_REPLACED".equals(entry.action()) || !name.equals(entry.entityRef())
                    || !Objects.equals(entry.reason(), reason) || !logs.sameContent(entry, after)) {
                throw TicketingException.conflict("REQUEST_CONFLICT", "该请求标识已用于其他操作");
            }
            List<String> savedCodes = codesFrom(readJson(entry.afterJson()));
            return new Replaced(name, savedCodes, changedFrom(entry.beforeJson(), savedCodes),
                    beijing(entry.occurredAtUtc()), true);
        }

        List<String> before = codesForAccount(account.id());
        if (before.equals(codes)) {
            Entry entry = append(admin, "CHECKER_GRANTS_REPLACED", "CHECKER_ACCOUNT", name, reason,
                    requestId, afterCodes(before), after);
            return new Replaced(name, codes, false, beijing(entry.occurredAtUtc()), false);
        }

        LocalDateTime now = nowUtc();
        jdbc.sql("DELETE FROM attraction_checker_grants WHERE account_id = :accountId")
                .param("accountId", account.id()).update();
        for (String code : codes) {
            jdbc.sql("""
                    INSERT INTO attraction_checker_grants (
                        account_id, attraction_id, granted_by_account_id, granted_at_utc
                    ) VALUES (:accountId, :attractionId, :grantor, :grantedAt)
                    """)
                    .param("accountId", account.id())
                    .param("attractionId", attractions.get(code))
                    .param("grantor", admin.id())
                    .param("grantedAt", now)
                    .update();
        }
        Entry entry = append(admin, "CHECKER_GRANTS_REPLACED", "CHECKER_ACCOUNT", name, reason,
                requestId, afterCodes(before), after);
        return new Replaced(name, codes, true, beijing(entry.occurredAtUtc()), false);
    }

    public List<CheckerView> list() {
        Map<String, List<String>> codes = new LinkedHashMap<>();
        List<CheckerCodeRow> rows = jdbc.sql("""
                SELECT a.username, t.code
                FROM accounts a
                LEFT JOIN attraction_checker_grants g ON g.account_id = a.id
                LEFT JOIN attractions t ON t.id = g.attraction_id
                WHERE a.role = 'CHECKER'
                ORDER BY a.username, t.code
                """).query((row, index) -> new CheckerCodeRow(row.getString("username"), row.getString("code"))).list();
        for (CheckerCodeRow row : rows) {
            List<String> values = codes.computeIfAbsent(row.username(), key -> new ArrayList<>());
            if (row.code() != null) {
                values.add(row.code());
            }
        }
        return codes.entrySet().stream()
                .map(entry -> new CheckerView(entry.getKey(), List.copyOf(entry.getValue())))
                .toList();
    }

    public List<String> codesForUsername(String username) {
        return jdbc.sql("""
                SELECT t.code
                FROM accounts a
                JOIN attraction_checker_grants g ON g.account_id = a.id
                JOIN attractions t ON t.id = g.attraction_id
                WHERE a.username = :username
                ORDER BY t.code
                """).param("username", username).query(String.class).list();
    }

    public List<String> codesForAccount(long accountId) {
        return jdbc.sql("""
                SELECT t.code
                FROM attraction_checker_grants g
                JOIN attractions t ON t.id = g.attraction_id
                WHERE g.account_id = :accountId
                ORDER BY t.code
                """).param("accountId", accountId).query(String.class).list();
    }

    public boolean hasGrant(long accountId, long attractionId) {
        return jdbc.sql("""
                SELECT 1 FROM attraction_checker_grants
                WHERE account_id = :accountId AND attraction_id = :attractionId
                """).param("accountId", accountId).param("attractionId", attractionId)
                .query(Integer.class).optional().isPresent();
    }

    private List<String> sortedCodes(List<String> attractionCodes) {
        if (attractionCodes == null) {
            throw TicketingException.invalid("授权景点列表必须为数组");
        }
        LinkedHashSet<String> distinct = new LinkedHashSet<>();
        for (String code : attractionCodes) {
            if (!VisitSessionCode.isValid(code)) {
                throw TicketingException.invalid("景点编号格式无效");
            }
            if (!distinct.add(code)) {
                throw TicketingException.invalid("授权景点列表不能重复");
            }
        }
        List<String> sorted = new ArrayList<>(distinct);
        sorted.sort(String::compareTo);
        return sorted;
    }

    private Map<String, Long> attractionIds(List<String> codes) {
        Map<String, Long> found = new LinkedHashMap<>();
        List<AttractionRow> rows = jdbc.sql("SELECT code, id FROM attractions")
                .query((row, index) -> new AttractionRow(row.getString("code"), row.getLong("id"))).list();
        for (AttractionRow row : rows) {
            found.put(row.code(), row.id());
        }
        for (String code : codes) {
            if (!found.containsKey(code)) {
                throw TicketingException.notFound("景点不存在：" + code);
            }
        }
        return found;
    }

    private ObjectNode afterChecker(String username, List<String> codes) {
        ObjectNode node = json.createObjectNode();
        node.put("username", username);
        node.put("role", "CHECKER");
        ArrayNode array = node.putArray("attractionCodes");
        codes.forEach(array::add);
        return node;
    }

    private ObjectNode afterCodes(List<String> codes) {
        ObjectNode node = json.createObjectNode();
        ArrayNode array = node.putArray("attractionCodes");
        codes.forEach(array::add);
        return node;
    }

    private boolean changedFrom(String beforeJson, List<String> codes) {
        if (beforeJson == null) {
            return true;
        }
        return !codesFrom(readJson(beforeJson)).equals(codes);
    }

    private static List<String> codesFrom(JsonNode node) {
        List<String> codes = new ArrayList<>();
        node.path("attractionCodes").forEach(item -> codes.add(item.asText()));
        return List.copyOf(codes);
    }

    private JsonNode readJson(String value) {
        if (value == null) {
            throw new IllegalStateException("操作日志缺少结果快照");
        }
        try {
            return json.readTree(value);
        } catch (Exception exception) {
            throw new IllegalStateException("操作日志结果快照格式无效", exception);
        }
    }

    private Entry append(AccountService.Principal admin, String action, String entityType, String entityRef,
                         String requestId, JsonNode after) {
        return append(admin, action, entityType, entityRef, null, requestId, null, after);
    }

    private Entry append(AccountService.Principal admin, String action, String entityType, String entityRef,
                         String reason, String requestId, JsonNode before, JsonNode after) {
        try {
            return logs.append(admin, action, entityType, entityRef, null, reason, requestId, before, after);
        } catch (DuplicateKeyException exception) {
            throw TicketingException.conflict("REQUEST_CONFLICT", "该请求标识已用于其他操作");
        }
    }

    private static String requireRequestId(String requestId) {
        if (requestId == null || !REQUEST_ID.matcher(requestId).matches()) {
            throw TicketingException.invalid("请求标识格式无效");
        }
        return requestId;
    }

    private LocalDateTime nowUtc() {
        return LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
    }

    private static OffsetDateTime beijing(LocalDateTime utc) {
        return utc.atOffset(ZoneOffset.UTC).atZoneSameInstant(TICKETING_ZONE).toOffsetDateTime();
    }

    public record Created(String username, String role, List<String> attractionCodes,
                          OffsetDateTime createdAt, boolean replayed) { }

    public record Replaced(String username, List<String> attractionCodes, boolean changed,
                           OffsetDateTime updatedAt, boolean replayed) { }

    public record CheckerView(String username, List<String> attractionCodes) { }

    private record AccountRow(long id, String role) { }

    private record AttractionRow(String code, long id) { }

    private record CheckerCodeRow(String username, String code) { }
}
