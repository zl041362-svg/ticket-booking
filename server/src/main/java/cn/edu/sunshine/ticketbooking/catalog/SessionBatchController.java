package cn.edu.sunshine.ticketbooking.catalog;

import java.time.*;
import java.time.temporal.ChronoUnit;
import java.security.MessageDigest;
import java.util.*;

import cn.edu.sunshine.ticketbooking.admin.OperationLogService;
import cn.edu.sunshine.ticketbooking.api.TicketingException;
import cn.edu.sunshine.ticketbooking.auth.AccountService;
import cn.edu.sunshine.ticketbooking.auth.AccountService.Principal;
import cn.edu.sunshine.ticketbooking.auth.AccountService.Role;
import cn.edu.sunshine.ticketbooking.report.ReportWriteGate;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.DeserializationFeature;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/admin/session-batches")
public class SessionBatchController {
    public record Ticket(String code, String name, Integer unitPriceFen, String refundPolicyCode) {}
    public record Slot(String start, String end, Integer cutoffMinutes, Integer capacity, List<Ticket> tickets) {}
    public record Input(String attractionCode, LocalDate from, LocalDate to, List<Integer> weekdays,
                        List<LocalDate> excludedDates, List<Slot> slots) {}
    public record Command(Input input, String digest, List<Integer> selected, String requestId) {}
    public record Item(int id, LocalDate date, String start, String end, Slot slot, String status,
                       String reason, String sessionCode) {
        Item result(String state, String why, String code) {
            return new Item(id, date, start, end, slot, state, why, code);
        }
        OffsetDateTime at(String time) {
            return date.atTime(LocalTime.parse(time)).atOffset(ZoneOffset.ofHours(8));
        }
    }
    public record Result(String batchId, String requestId, Input input, String digest, List<Integer> selected,
                         List<Item> items, int total, int created, int skipped, int failed, int pending) {}
    private record Batch(String id, long attraction, Command command, List<Item> targets) {}

    private final AccountService accounts;
    private final JdbcClient db;
    private final ObjectMapper json;
    private final ObjectMapper strict;
    private final TransactionTemplate tx;
    private final Restrictions restrictions;
    private final AdminCatalogService catalog;
    private final OperationLogService logs;
    private final ReportWriteGate gate;
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(SessionBatchController.class);

    SessionBatchController(AccountService accounts, JdbcClient db, ObjectMapper json, PlatformTransactionManager manager,
                           Restrictions restrictions, AdminCatalogService catalog, OperationLogService logs, ReportWriteGate gate) {
        this.accounts = accounts;
        this.db = db;
        this.json = json;
        strict = json.copy().disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        this.restrictions = restrictions;
        this.catalog = catalog;
        this.logs = logs;
        this.gate = gate;
        tx = new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw TicketingException.invalid(message);
    }

    private <T> T parse(JsonNode body, Class<T> type) {
        require(body != null && body.isObject(), "请提供排期参数");
        try {
            return strict.treeToValue(body, type);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw TicketingException.invalid("排期参数格式错误，请检查日期、整数票额和单价（分）");
        }
    }

    private static Input normalize(Input input) {
        require(input != null && VisitSessionCode.isValid(input.attractionCode()), "请选择景点");
        require(input.from() != null && input.to() != null && !input.from().isAfter(input.to())
                && ChronoUnit.DAYS.between(input.from(), input.to()) < 31
                && input.from().getYear() >= 1001 && input.to().getYear() <= 9999, "日期范围应为 1 至 31 天");
        require(input.weekdays() != null && !input.weekdays().isEmpty()
                && input.weekdays().stream().allMatch(n -> n != null && n >= 1 && n <= 7), "请选择适用星期");
        List<LocalDate> excluded = input.excludedDates() == null ? List.of() : input.excludedDates();
        require(excluded.stream().noneMatch(Objects::isNull), "排除日期无效");
        require(input.slots() != null && !input.slots().isEmpty() && input.slots().size() <= 100
                && input.slots().stream().noneMatch(Objects::isNull), "请填写 1 至 100 个时段");
        return new Input(input.attractionCode(), input.from(), input.to(),
                input.weekdays().stream().distinct().sorted().toList(), excluded.stream().distinct().sorted().toList(), input.slots());
    }

    private static boolean validTime(String value) {
        return value != null && value.matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]");
    }

    private static String invalidSlot(Slot slot) {
        if (!validTime(slot.start()) || !validTime(slot.end()) || slot.start().compareTo(slot.end()) >= 0
                || slot.cutoffMinutes() == null || slot.cutoffMinutes() < 0) return "INVALID_TIME";
        if (slot.capacity() == null || slot.capacity() < 0) return "INVALID_CAPACITY";
        if (slot.tickets() == null || slot.tickets().isEmpty()) return "NO_TICKET_TYPE";
        var codes = new HashSet<String>();
        for (var t : slot.tickets()) {
            if (t == null || !VisitSessionCode.isValid(t.code()) || !codes.add(t.code()) || t.name() == null
                    || t.name().isBlank() || t.name().length() > 80 || t.unitPriceFen() == null || t.unitPriceFen() < 0
                    || !("NO_REFUND".equals(t.refundPolicyCode()) || "FULL_REFUND_BEFORE_START".equals(t.refundPolicyCode())))
                return "INVALID_TICKET";
        }
        return null;
    }

    private static List<Item> expand(Input input) {
        var items = new ArrayList<Item>();
        for (var day = input.from(); !day.isAfter(input.to()); day = day.plusDays(1)) {
            if (!input.weekdays().contains(day.getDayOfWeek().getValue()) || input.excludedDates().contains(day)) continue;
            for (var slot : input.slots()) {
                require(items.size() < 100, "展开目标不能超过 100 个");
                String reason = invalidSlot(slot);
                if (reason == null) {
                    for (var other : items) {
                        if (!day.equals(other.date()) || !"READY".equals(other.status())) continue;
                        if (slot.start().compareTo(other.end()) < 0 && slot.end().compareTo(other.start()) > 0) {
                            reason = slot.start().equals(other.start()) && slot.end().equals(other.end())
                                    ? "BATCH_DUPLICATE" : "BATCH_OVERLAP";
                            break;
                        }
                    }
                }
                items.add(new Item(items.size()+1, day, slot.start(), slot.end(), slot,
                        reason == null ? "READY" : "SKIPPED", reason, null));
            }
        }
        require(!items.isEmpty(), "没有符合条件的排期日期");
        return items;
    }

    private long attraction(Input input) {
        return db.sql("SELECT id FROM attractions WHERE code=?").param(input.attractionCode())
                .query(Long.class).optional().orElseThrow(() -> TicketingException.notFound("景点不存在"));
    }

    private Item inspect(long attraction, Item item, boolean lock) {
        if (item.reason() != null) return item;
        var start = item.at(item.start());
        var end = item.at(item.end());
        var window = lock ? restrictions.lock(attraction, start.toLocalDateTime(), end.toLocalDateTime(), true)
                : restrictions.inspectForPreview(attraction, start, end);
        String reason = db.sql("""
                SELECT CASE WHEN starts_at=? AND ends_at=? THEN 'EXISTING' ELSE 'OVERLAP' END
                FROM visit_sessions WHERE attraction_id=? AND starts_at < ? AND ends_at > ? LIMIT 1
                """).param(start.toLocalDateTime()).param(end.toLocalDateTime()).param(attraction)
                .param(end.toLocalDateTime()).param(start.toLocalDateTime()).query(String.class).optional().orElse(null);
        if (reason == null) reason = window.sale();
        if (reason == null && !window.now().isBefore(start.minusMinutes(item.slot().cutoffMinutes()))) reason = "SALES_CLOSED";
        return reason == null ? item : item.result("SKIPPED", reason, null);
    }

    private String digest(Input input) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(input)));
        } catch (Exception ex) { throw new IllegalStateException(ex); }
    }

    private Result result(String id, Command command, List<Item> rows) {
        int created = 0, skipped = 0, failed = 0;
        for (var row : rows) {
            switch (row.status()) {
                case "CREATED" -> created++;
                case "SKIPPED" -> skipped++;
                case "FAILED" -> failed++;
            }
        }
        return new Result(id, command.requestId(), command.input(), command.digest(), command.selected(), rows,
                rows.size(), created, skipped, failed, rows.size()-created-skipped-failed);
    }

    @ModelAttribute
    void preventCaching(jakarta.servlet.http.HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
    }

    @PostMapping("/preview")
    public Result preview(@RequestHeader(value="Authorization", required=false) String header, @RequestBody JsonNode body) {
        accounts.require(header, Role.ADMIN);
        var normalized = normalize(parse(body, Input.class));
        long attraction = attraction(normalized);
        var rows = expand(normalized).stream().map(i -> inspect(attraction, i, false)).toList();
        var selected = rows.stream().filter(i -> i.reason() == null).map(Item::id).toList();
        return result(null, new Command(normalized, digest(normalized), selected, null), rows);
    }

    @PostMapping
    public Result submit(@RequestHeader(value="Authorization", required=false) String header, @RequestBody JsonNode body) {
        var admin = accounts.require(header, Role.ADMIN);
        var request = parse(body, Command.class);
        var input = normalize(request.input());
        var targets = expand(input);
        require(request.requestId() != null && request.requestId().matches("[A-Za-z0-9_-]{1,64}"), "请求号无效");
        require(request.selected() != null && request.selected().stream()
                .allMatch(n -> n != null && n >= 1 && n <= targets.size()), "所选项不存在");
        var command = new Command(input, request.digest(), request.selected().stream().distinct().sorted().toList(), request.requestId());
        var batch = byRequest(admin, command);
        if (batch == null) {
            require(digest(input).equals(command.digest()), "模板已修改，请重新预览");
            try {
                batch = tx.execute(s -> create(admin, command, targets));
            } catch (DuplicateKeyException ex) {
                batch = byRequest(admin, command);
                if (batch == null) throw ex;
            }
        }
        if (!batch.command().equals(command))
            throw TicketingException.conflict("REQUEST_CONFLICT", "请求号已使用，请重新预览并更换请求号");
        resume(admin, batch);
        return read(batch);
    }

    private Batch byRequest(Principal admin, Command command) {
        return db.sql("SELECT * FROM session_batches WHERE admin_id=? AND request_id=?")
                .param(admin.id()).param(command.requestId()).query(this::decode).optional().orElse(null);
    }

    private Batch decode(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        try {
            Command command = json.readValue(row.getString("snapshot"), Command.class);
            return new Batch(row.getString("id"), row.getLong("attraction_id"), command, expand(command.input()));
        } catch (java.io.IOException ex) { throw new IllegalStateException(ex); }
    }

    private Batch create(Principal admin, Command command, List<Item> targets) {
        gate.enterWriter();
        String id = UUID.randomUUID().toString().replace("-", "");
        long attraction = attraction(command.input());
        var snapshot = json.valueToTree(command);
        db.sql("INSERT INTO session_batches(id,admin_id,attraction_id,request_id,digest,snapshot) VALUES(?,?,?,?,?,?)")
                .param(id).param(admin.id()).param(attraction).param(command.requestId()).param(command.digest())
                .param(snapshot.toString()).update();
        for (var item : targets) {
            db.sql("INSERT INTO session_batch_items(batch_id,item_no,status) VALUES(?,?,'PENDING')")
                    .param(id).param(item.id()).update();
        }
        logs.append(admin,"SESSION_BATCH_CREATED","SESSION_BATCH",id,attraction,"批量排期","B-"+id,null,snapshot);
        return new Batch(id, attraction, command, targets);
    }

    // Each target commits independently. Never replace another worker's completed result after a rollback.
    private void resume(Principal admin, Batch batch) {
        var todo = db.sql("""
                SELECT item_no FROM session_batch_items WHERE batch_id=? AND status IN ('PENDING','FAILED')
                ORDER BY item_no
                """).param(batch.id()).query(Integer.class).list();
        for (int n : todo) {
            try {
                tx.executeWithoutResult(s -> process(admin, batch, batch.targets().get(n-1)));
            } catch (RuntimeException ex) {
                LOG.warn("排期批次 {} 第 {} 项回滚", batch.id(), n, ex);
                tx.executeWithoutResult(s -> db.sql("""
                        UPDATE session_batch_items SET status='FAILED',reason='WRITE_FAILED'
                        WHERE batch_id=? AND item_no=? AND status IN ('PENDING','FAILED')
                        """).param(batch.id()).param(n).update());
            }
        }
    }

    private void process(Principal admin, Batch batch, Item target) {
        gate.enterWriter();
        String state = db.sql("SELECT status FROM session_batch_items WHERE batch_id=? AND item_no=? FOR UPDATE")
                .param(batch.id()).param(target.id()).query(String.class).single();
        if (!state.equals("PENDING") && !state.equals("FAILED")) return;
        var item = inspect(batch.attraction(), target, true);
        String key = "B-" + batch.id() + "-" + item.id();
        if (item.reason() == null && !batch.command().selected().contains(item.id()))
            item = item.result("SKIPPED", "DESELECTED", null);
        if (item.reason() == null) {
            var slot = item.slot();
            String code = "B" + batch.id().substring(0, 26).toUpperCase(Locale.ROOT) + "-" + item.id();
            var start = item.at(item.start());
            catalog.createSession(admin, key+"-S", code, batch.command().input().attractionCode(),
                    start, item.at(item.end()), start.minusMinutes(slot.cutoffMinutes()), slot.capacity(),
                    "批量排期 " + batch.id() + " 第 " + item.id() + " 项");
            int i = 0;
            for (var t : slot.tickets())
                catalog.createTicketType(admin, code, key+"-T"+(++i), t.code(), t.name(), t.unitPriceFen(), null, t.refundPolicyCode());
            item = item.result("CREATED", null, code);
        }
        db.sql("UPDATE session_batch_items SET status=?, reason=?, session_code=? WHERE batch_id=? AND item_no=?")
                .param(item.status()).param(item.reason()).param(item.sessionCode()).param(batch.id()).param(item.id()).update();
        logs.append(admin,"SESSION_BATCH_ITEM","SESSION_BATCH",batch.id(),batch.attraction(),item.reason(),
                key,null,json.valueToTree(item));
    }

    @GetMapping("/by-request/{requestId}")
    public Result progress(@RequestHeader(value="Authorization", required=false) String header,
                           @PathVariable String requestId) {
        var admin = accounts.require(header, Role.ADMIN);
        return read(db.sql("SELECT * FROM session_batches WHERE admin_id=? AND request_id=?")
                .param(admin.id()).param(requestId).query(this::decode).optional()
                .orElseThrow(() -> TicketingException.notFound("未找到本人排期请求")));
    }

    @GetMapping("/{id}")
    public Result get(@RequestHeader(value="Authorization", required=false) String header, @PathVariable String id) {
        var admin = accounts.require(header, Role.ADMIN);
        return read(db.sql("SELECT * FROM session_batches WHERE admin_id=? AND id=?")
                .param(admin.id()).param(id).query(this::decode).optional()
                .orElseThrow(() -> TicketingException.notFound("未找到本人排期批次")));
    }

    private Result read(Batch batch) {
        var items = db.sql("SELECT * FROM session_batch_items WHERE batch_id=? ORDER BY item_no")
                .param(batch.id()).query((rs,n) -> batch.targets().get(rs.getInt("item_no")-1)
                        .result(rs.getString("status"),rs.getString("reason"),rs.getString("session_code"))).list();
        return result(batch.id(), batch.command(), items);
    }
}
