package cn.edu.sunshine.ticketbooking.catalog;

import cn.edu.sunshine.ticketbooking.admin.OperationLogService;
import cn.edu.sunshine.ticketbooking.api.TicketingException;
import cn.edu.sunshine.ticketbooking.auth.AccountService.Principal;
import cn.edu.sunshine.ticketbooking.order.RefundPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.nio.charset.StandardCharsets;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

@Service
public class ClosureService {
    private static final ZoneOffset BEIJING = ZoneOffset.ofHours(8);
    private static final Set<String> KINDS = Set.of("SALES_PAUSE", "TEMPORARY_CLOSURE");
    private static final Set<String> STATES = Set.of("QUEUED", "PENDING", "IN_PROGRESS", "DONE", "NO_ACTION");
    private final JdbcClient db;
    private final ObjectMapper json;
    private final ObjectMapper historicalJson;
    private final Restrictions restrictions;
    private final OperationLogService logs;
    private final TransactionTemplate tx;
    private final byte[] cursorKey = new byte[32];

    ClosureService(JdbcClient db, ObjectMapper json, Restrictions restrictions, OperationLogService logs,
                   PlatformTransactionManager manager) {
        this.db = db;
        this.json = json;
        historicalJson = json.copy().disable(DeserializationFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE);
        this.restrictions = restrictions;
        this.logs = logs;
        tx = new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        new SecureRandom().nextBytes(cursorKey);
    }

    public record Input(String attractionCode, String kind, OffsetDateTime startsAt, OffsetDateTime endsAt,
                        String reason, String notice) {}
    public record Publish(Input input, Long version, String digest, String requestId) {}
    public record Reopen(Long version, String reason, String requestId) {}
    public record Handling(Long version, String state, String assignee, String opinion, String requestId) {}
    public record Session(String code, OffsetDateTime startsAt, OffsetDateTime endsAt,
                          int capacity, int reserved, int sold) {}
    public record Counts(int pendingPayment, int paidUnused, int partiallyUsed, int refundProcessing, int historical) {}
    public record Preview(Input input, long version, String digest, List<Session> sessions, Counts counts, int orderCount) {}
    public record Announcement(String id, String attractionCode, String kind, OffsetDateTime startsAt,
                               OffsetDateTime endsAt, String reason, String notice, long publishedVersion,
                               long controlVersion, OffsetDateTime publishedAt, OffsetDateTime reopenedAt,
                               String state, int orderCount) {}
    public record Published(Announcement announcement, Preview impact, boolean replayed) {}
    public record Reopened(Announcement announcement, boolean replayed) {}
    public record Followup(String id, String orderNo, String sessionCode, String publishedStatus,
                           int publishedQuantity, int publishedUsed, int publishedUnused, String currentStatus,
                           int currentUsed, int currentUnused, String action, String state, String assignee,
                           String opinion, long version, OffsetDateTime updatedAt, int attempts, String lastError) {}
    public record FollowupPage(List<Followup> items, String nextCursor) {}
    private record Fact(long id, String orderNo, String sessionCode, String status, int quantity, int used, int unused,
                        String policy, OffsetDateTime startsAt, OffsetDateTime endsAt, OffsetDateTime deadline) {}
    private record Impact(Preview preview, List<Fact> orders) {}
    private record Stored(long id, long attraction, String code, String kind, OffsetDateTime start, OffsetDateTime end,
                          String reason, String notice, long publicationVersion, long controlVersion,
                          OffsetDateTime publishedAt, OffsetDateTime reopenedAt, int orderCount) {}
    private record Work(long id, String orderNo, String sessionCode, String publishedStatus, int quantity, int used,
                        int unused, String state, String assignee, String opinion, long version,
                        OffsetDateTime updatedAt, int attempts, String lastError, Fact current) {}

    private static void require(boolean condition, String message) {
        if (!condition) throw TicketingException.invalid(message);
    }
    private static String text(String value, int length, String field, boolean required) {
        String normalized = value == null ? "" : value.strip();
        require((!required || !normalized.isEmpty()) && normalized.length() <= length, field + "格式或长度无效");
        return normalized;
    }
    private static void requestId(String request) {
        require(request != null && request.matches("[A-Za-z0-9_-]{1,64}"), "请求号无效");
    }
    private static Input normalize(Input input) {
        require(input != null && VisitSessionCode.isValid(input.attractionCode()), "请选择景点");
        require(KINDS.contains(input.kind() == null ? "" : input.kind()), "限制类型无效");
        require(input.startsAt() != null && input.endsAt() != null, "请输入限制起止时间");
        var start = input.startsAt().withOffsetSameInstant(BEIJING).truncatedTo(ChronoUnit.MICROS);
        var end = input.endsAt().withOffsetSameInstant(BEIJING).truncatedTo(ChronoUnit.MICROS);
        require(start.getYear() >= 1001 && end.getYear() <= 9999 && start.isBefore(end), "结束时间须晚于开始时间");
        return new Input(input.attractionCode(), input.kind(), start, end,
                text(input.reason(),255,"原因",true), text(input.notice(),1024,"公告",true));
    }
    private long attraction(String code) {
        require(VisitSessionCode.isValid(code), "景点编号无效");
        return db.sql("SELECT id FROM attractions WHERE code=?").param(code).query(Long.class).optional()
                .orElseThrow(() -> TicketingException.notFound("景点不存在"));
    }
    private long control(long site, boolean lock) {
        return db.sql("SELECT version FROM attraction_controls WHERE attraction_id=?" + (lock ? " FOR UPDATE" : ""))
                .param(site).query(Long.class).optional().orElseThrow(() ->
                        TicketingException.conflict("CONTROL_MISSING", "景点控制记录缺失，请核对配置"));
    }
    private static LocalDateTime utc(OffsetDateTime time) { return time.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime(); }
    private static OffsetDateTime bj(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        return rs.getObject(column, LocalDateTime.class).atOffset(BEIJING);
    }
    private static OffsetDateTime utcTime(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        var value = rs.getObject(column, LocalDateTime.class);
        return value == null ? null : value.atOffset(ZoneOffset.UTC).withOffsetSameInstant(BEIJING);
    }
    private String jsonString(Object value) {
        try { return json.writeValueAsString(value); }
        catch (Exception e) { throw new IllegalStateException("无法保存公告快照", e); }
    }
    private <T> T decode(JsonNode value, Class<T> type) {
        try { return historicalJson.treeToValue(value, type); }
        catch (Exception e) { throw new IllegalStateException("无法读取公告快照", e); }
    }
    private String digest(Object value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(value))); }
        catch (Exception e) { throw new IllegalStateException("无法计算预览摘要", e); }
    }

    private static final String FACT_COLUMNS = """
            o.id,o.order_no,o.session_code,o.status,o.quantity,o.refund_policy_code,o.starts_at,o.ends_at,o.pay_deadline_at_utc,
            (SELECT COUNT(*) FROM electronic_tickets t WHERE t.order_id=o.id AND t.status='USED') AS used_count,
            (SELECT COUNT(*) FROM electronic_tickets t WHERE t.order_id=o.id AND t.status='UNUSED') AS unused_count
            """;
    private static Fact fact(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Fact(rs.getLong("id"),rs.getString("order_no"),rs.getString("session_code"),rs.getString("status"),
                rs.getInt("quantity"),rs.getInt("used_count"),rs.getInt("unused_count"),rs.getString("refund_policy_code"),
                bj(rs,"starts_at"),bj(rs,"ends_at"),utcTime(rs,"pay_deadline_at_utc"));
    }
    private Impact impact(long site, Input input, long version) {
        var sessions = db.sql("""
                SELECT code,starts_at,ends_at,capacity,reserved_count,sold_count FROM visit_sessions
                WHERE attraction_id=? AND starts_at<? AND ends_at>? ORDER BY starts_at,code
                """).params(site,input.endsAt().toLocalDateTime(),input.startsAt().toLocalDateTime())
                .query((rs,i)->new Session(rs.getString("code"),bj(rs,"starts_at"),bj(rs,"ends_at"),rs.getInt("capacity"),
                        rs.getInt("reserved_count"),rs.getInt("sold_count"))).list();
        var orders = db.sql("SELECT " + FACT_COLUMNS + """
                FROM ticket_orders o JOIN visit_sessions v ON v.id=o.session_id
                WHERE v.attraction_id=? AND o.starts_at<? AND o.ends_at>? ORDER BY o.id
                """).params(site,input.endsAt().toLocalDateTime(),input.startsAt().toLocalDateTime()).query(ClosureService::fact).list();
        int pending=0, paid=0, partial=0, refund=0, history=0;
        for (Fact order : orders) {
            switch (order.status()) {
                case "PENDING_PAYMENT" -> pending++;
                case "PAID" -> {
                    if (order.unused() == 0) history++;
                    else if (order.used() > 0) partial++;
                    else paid++;
                }
                case "REFUND_REVIEWING", "REFUNDING" -> refund++;
                default -> history++;
            }
        }
        String digest = digest(List.of(input,version,sessions,orders));
        return new Impact(new Preview(input,version,digest,sessions,new Counts(pending,paid,partial,refund,history),orders.size()),orders);
    }

    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    public Preview preview(Input raw) {
        var input = normalize(raw);
        require(input.endsAt().isAfter(restrictions.now()),"结束时间须尚未过去");
        long site = attraction(input.attractionCode());
        return impact(site,input,control(site,false)).preview();
    }

    public Published publish(Principal admin, Publish raw) {
        require(raw != null && raw.version() != null && raw.version() >= 0 && raw.digest() != null
                && raw.digest().matches("[a-f0-9]{64}"), "请先预览影响范围");
        requestId(raw.requestId());
        var command = new Publish(normalize(raw.input()),raw.version(),raw.digest(),raw.requestId());
        JsonNode content = json.valueToTree(command);
        return idempotent(admin,command.requestId(),"CLOSURE_PUBLISHED",content,Published.class,()->{
            long site = attraction(command.input().attractionCode());
            long version = control(site,true);
            Published prior = replay(admin,command.requestId(),"CLOSURE_PUBLISHED",content,Published.class);
            if (prior != null) return prior;
            var now = restrictions.now();
            require(command.input().endsAt().isAfter(now),"结束时间须尚未过去");
            var impact = impact(site,command.input(),version);
            if (version != command.version() || !impact.preview().digest().equals(command.digest())) {
                throw TicketingException.conflict("CLOSURE_PREVIEW_CHANGED","限制版本或影响订单已变化，请重新确认预览")
                        .preview(impact.preview());
            }
            var input = command.input();
            var keys = new GeneratedKeyHolder();
            db.sql("""
                    INSERT INTO attraction_closures(attraction_id,kind,starts_at,ends_at,published_at_utc,reason,notice,version)
                    VALUES (?,?,?,?,?,?,?,?)
                    """).params(site,input.kind(),input.startsAt().toLocalDateTime(),input.endsAt().toLocalDateTime(),
                    utc(now),input.reason(),input.notice(),version+1).update(keys,"id");
            long id = keys.getKeyAs(Number.class).longValue();
            bump(site);
            for (Fact order : impact.orders()) {
                db.sql("""
                        INSERT INTO closure_impacted_orders(closure_id,order_id,order_no,session_code,published_status,
                          published_quantity,published_used,published_unused,created_at_utc,next_attempt_at_utc)
                        VALUES (?,?,?,?,?,?,?,?,?,?)
                        """).params(id,order.id(),order.orderNo(),order.sessionCode(),order.status(),order.quantity(),
                        order.used(),order.unused(),utc(now),utc(now)).update();
            }
            var result = new Published(view(stored(id),now),impact.preview(),false);
            event(id,"PUBLISHED",actor(admin),command.requestId(),now,json.valueToTree(result));
            record(admin,"CLOSURE_PUBLISHED",Long.toString(id),site,input.reason(),command.requestId(),null,content,result);
            return result;
        });
    }

    private static String actor(Principal admin) { return "ADMIN:" + admin.id(); }
    private void bump(long site) {
        db.sql("UPDATE attraction_controls SET version=version+1 WHERE attraction_id=?").param(site).update();
    }
    private void event(long id, String type, String actor, String request, OffsetDateTime time, JsonNode snapshot) {
        db.sql("""
                INSERT INTO closure_events(closure_id,event_kind,actor_ref,request_id,occurred_at_utc,snapshot)
                VALUES (?,?,?,?,?,CAST(? AS JSON))
                """).params(id,type,actor,request,utc(time),jsonString(snapshot)).update();
    }
    private void record(Principal admin, String action, String ref, long site, String reason, String request,
                        JsonNode before, JsonNode command, Object result) {
        var after = json.createObjectNode();
        after.set("command",command);
        after.set("result",json.valueToTree(result));
        logs.append(admin,action,"CLOSURE",ref,site,reason,request,before,after);
    }
    private <T> T replay(Principal admin, String request, String action, JsonNode command, Class<T> type) {
        var prior = logs.find(admin.id(),request);
        if (prior.isEmpty()) return null;
        var log = prior.get();
        JsonNode saved;
        try { saved = json.readTree(log.afterJson()); command = json.readTree(jsonString(command)); }
        catch (Exception e) { throw TicketingException.conflict("REQUEST_CONFLICT","请求号已用于其他操作"); }
        if (!action.equals(log.action()) || saved == null || !command.equals(saved.path("command")))
            throw TicketingException.conflict("REQUEST_CONFLICT","请求号已用于其他内容");
        var result = saved.path("result").deepCopy();
        if (result instanceof com.fasterxml.jackson.databind.node.ObjectNode object && object.has("replayed"))
            object.put("replayed",true);
        return decode(result,type);
    }
    private <T> T idempotent(Principal admin, String request, String action, JsonNode content, Class<T> type, Supplier<T> operation) {
        T prior = replay(admin,request,action,content,type);
        if (prior != null) return prior;
        try { return tx.execute(status -> operation.get()); }
        catch (DuplicateKeyException error) {
            prior = replay(admin,request,action,content,type);
            if (prior != null) return prior;
            throw TicketingException.conflict("REQUEST_CONFLICT","公告或请求号已发生变化，请重新查询");
        }
    }

    private static final String STORED_SQL = """
            SELECT c.id,c.attraction_id,a.code,c.kind,c.starts_at,c.ends_at,c.reason,c.notice,c.version,
                   ac.version AS control_version,c.published_at_utc,c.reopened_at_utc,
                   (SELECT COUNT(*) FROM closure_impacted_orders i WHERE i.closure_id=c.id) AS order_count
            FROM attraction_closures c JOIN attractions a ON a.id=c.attraction_id
            JOIN attraction_controls ac ON ac.attraction_id=c.attraction_id
            """;
    private static Stored readStored(java.sql.ResultSet rs,int i) throws java.sql.SQLException {
        return new Stored(rs.getLong("id"),rs.getLong("attraction_id"),rs.getString("code"),rs.getString("kind"),
                bj(rs,"starts_at"),bj(rs,"ends_at"),rs.getString("reason"),rs.getString("notice"),rs.getLong("version"),
                rs.getLong("control_version"),utcTime(rs,"published_at_utc"),utcTime(rs,"reopened_at_utc"),rs.getInt("order_count"));
    }
    private Stored stored(long id) {
        return db.sql(STORED_SQL+" WHERE c.id=?").param(id).query(ClosureService::readStored).optional()
                .orElseThrow(()->TicketingException.notFound("公告不存在"));
    }
    private static String state(Stored closure, OffsetDateTime now) {
        if (closure.reopenedAt()!=null && !closure.reopenedAt().isAfter(now)) return "REOPENED";
        if (!closure.end().isAfter(now)) return "ENDED";
        return closure.start().isAfter(now) ? "SCHEDULED" : "ACTIVE";
    }
    private static Announcement view(Stored closure, OffsetDateTime now) {
        return new Announcement(Long.toString(closure.id()),closure.code(),closure.kind(),closure.start(),closure.end(),
                closure.reason(),closure.notice(),closure.publicationVersion(),closure.controlVersion(),closure.publishedAt(),
                closure.reopenedAt(),state(closure,now),closure.orderCount());
    }
    public List<Announcement> list(String attractionCode) {
        long site=attraction(attractionCode);
        var now=restrictions.now();
        return db.sql(STORED_SQL+" WHERE c.attraction_id=? ORDER BY c.published_at_utc DESC,c.id DESC")
                .param(site).query(ClosureService::readStored).list().stream().map(c->view(c,now)).toList();
    }

    public Reopened reopen(Principal admin, long id, Reopen raw) {
        require(raw != null && raw.version()!=null && raw.version()>=0,"请刷新公告版本");
        requestId(raw.requestId());
        var command = new Reopen(raw.version(),text(raw.reason(),255,"解除原因",true),raw.requestId());
        JsonNode content = json.valueToTree(Map.of("closureId",Long.toString(id),"input",command));
        return idempotent(admin,command.requestId(),"CLOSURE_REOPENED",content,Reopened.class,()->{
            long site=stored(id).attraction();
            long version=control(site,true);
            Reopened prior=replay(admin,command.requestId(),"CLOSURE_REOPENED",content,Reopened.class);
            if(prior!=null) return prior;
            var closure=stored(id);
            var now=restrictions.now();
            if(version!=command.version()) throw TicketingException.conflict("CLOSURE_VERSION_CHANGED","公告版本已变化，请刷新确认");
            if(closure.reopenedAt()!=null || !closure.end().isAfter(now))
                throw TicketingException.conflict("CLOSURE_ALREADY_RELEASED","限制已解除或自然结束");
            var before=view(closure,now);
            db.sql("UPDATE attraction_closures SET reopened_at_utc=? WHERE id=?").params(utc(now),id).update();
            bump(site);
            var result = new Reopened(view(stored(id),now),false);
            event(id,"REOPENED",actor(admin),command.requestId(),now,json.valueToTree(Map.of("reason",command.reason(),"result",result)));
            record(admin,"CLOSURE_REOPENED",Long.toString(id),site,command.reason(),command.requestId(),json.valueToTree(before),content,result);
            return result;
        });
    }

    // The current order facts are read without taking order locks. The publisher never waits on a trade lock
    // while holding the attraction control row. Follow-up operations only change the independent handling record.
    private static final String WORK_SQL = """
            SELECT i.id AS work_id,i.order_no AS work_order,i.session_code AS work_session,i.published_status,
                   i.published_quantity,i.published_used,i.published_unused,i.state AS work_state,i.assignee,i.opinion,
                   i.version AS work_version,i.updated_at_utc,i.attempts,i.last_error,
            """+FACT_COLUMNS+" FROM closure_impacted_orders i JOIN ticket_orders o ON o.id=i.order_id ";
    private static Work readWork(java.sql.ResultSet rs,int i) throws java.sql.SQLException {
        return new Work(rs.getLong("work_id"),rs.getString("work_order"),rs.getString("work_session"),rs.getString("published_status"),
                rs.getInt("published_quantity"),rs.getInt("published_used"),rs.getInt("published_unused"),rs.getString("work_state"),
                rs.getString("assignee"),rs.getString("opinion"),rs.getLong("work_version"),utcTime(rs,"updated_at_utc"),
                rs.getInt("attempts"),rs.getString("last_error"),fact(rs,i));
    }
    private Work work(long closureId,String orderNo) {
        return db.sql(WORK_SQL+" WHERE i.closure_id=? AND i.order_no=?").params(closureId,orderNo)
                .query(ClosureService::readWork).optional().orElseThrow(()->TicketingException.notFound("受影响订单不存在"));
    }
    private static String action(Stored closure, Fact current, OffsetDateTime now) {
        if (!"TEMPORARY_CLOSURE".equals(closure.kind()) || "REOPENED".equals(state(closure,now)) || "ENDED".equals(state(closure,now)))
            return "NO_ACTION";
        if ("PENDING_PAYMENT".equals(current.status()) && current.deadline().isAfter(now)) return "WAIT_PAYMENT";
        if ("REFUND_REVIEWING".equals(current.status()) || "REFUNDING".equals(current.status())) return "REFUND_PROCESSING";
        if (!"PAID".equals(current.status()) || current.unused()==0 || !current.endsAt().isAfter(now)) return "NO_ACTION";
        if (current.used()==0 && current.startsAt().isAfter(now) && RefundPolicy.isRefundable(current.policy())) return "REFUND_AVAILABLE";
        return "ASSISTANCE";
    }
    private static Followup followup(Stored closure, Work work, OffsetDateTime now) {
        var action=action(closure,work.current(),now);
        String state=work.state();
        if (!"DONE".equals(state) && "NO_ACTION".equals(action)) state="NO_ACTION";
        else if ("NO_ACTION".equals(state) && !"NO_ACTION".equals(action)) state="PENDING";
        return new Followup(Long.toString(work.id()),work.orderNo(),work.sessionCode(),work.publishedStatus(),work.quantity(),
                work.used(),work.unused(),work.current().status(),work.current().used(),work.current().unused(),action,state,
                work.assignee(),work.opinion(),work.version(),work.updatedAt(),work.attempts(),work.lastError());
    }
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public FollowupPage orders(long account,long id,String filter,String cursor,int limit) {
        require("ALL".equals(filter)||STATES.contains(filter),"跟进状态无效");
        require(limit>=1&&limit<=100,"每页 1 至 100 条");
        var closure=stored(id);
        var now=restrictions.now();
        // All rows for one publication share its immutable creation time; id is the tie-breaker.
        var rows=db.sql(WORK_SQL+" WHERE i.closure_id=? ORDER BY i.created_at_utc DESC,i.id DESC")
                .param(id).query(ClosureService::readWork).list().stream().map(w->followup(closure,w,now))
                .filter(w->"ALL".equals(filter)||filter.equals(w.state())).toList();
        int start=0;
        if(cursor!=null) {
            require(cursor.matches("[1-9][0-9]{0,18}\\.[A-Za-z0-9_-]{43}"),"游标无效，请刷新第一页");
            String key=cursor.substring(0,cursor.indexOf('.'));
            require(MessageDigest.isEqual(cursor.getBytes(StandardCharsets.UTF_8),
                    signCursor(account,id,filter,key).getBytes(StandardCharsets.UTF_8)),"游标无效，请刷新第一页");
            var match=rows.stream().filter(r->r.id().equals(key)).findFirst();
            require(match.isPresent(),"游标已过期，请刷新第一页");
            start=rows.indexOf(match.orElseThrow())+1;
        }
        int end=Math.min(start+limit,rows.size());
        return new FollowupPage(rows.subList(start,end),end<rows.size()?signCursor(account,id,filter,rows.get(end-1).id()):null);
    }

    private String signCursor(long account,long closure,String filter,String id) {
        try {
            var mac=Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(cursorKey,"HmacSHA256"));
            var bytes=mac.doFinal((account+":"+closure+":"+filter+":"+id).getBytes(StandardCharsets.UTF_8));
            return id+"."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        } catch(java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    public Followup handle(Principal admin,long id,String orderNo,Handling raw) {
        require(raw!=null && raw.version()!=null && raw.version()>=0 && Set.of("PENDING","IN_PROGRESS","DONE","RETRY").contains(raw.state()==null?"":raw.state()),"跟进参数无效");
        requestId(raw.requestId());
        var command=new Handling(raw.version(),raw.state(),text(raw.assignee(),80,"负责人",!"RETRY".equals(raw.state())),
                text(raw.opinion(),255,"处理意见","DONE".equals(raw.state())),raw.requestId());
        JsonNode content=json.valueToTree(Map.of("closureId",Long.toString(id),"orderNo",orderNo,"input",command));
        return idempotent(admin,command.requestId(),"CLOSURE_HANDLING",content,Followup.class,()->{
            var closure=stored(id);
            db.sql("SELECT id FROM closure_impacted_orders WHERE closure_id=? AND order_no=? FOR UPDATE")
                    .params(id,orderNo).query(Long.class).optional().orElseThrow(()->TicketingException.notFound("受影响订单不存在"));
            Followup prior=replay(admin,command.requestId(),"CLOSURE_HANDLING",content,Followup.class);
            if(prior!=null) return prior;
            var work=work(id,orderNo);
            var now=restrictions.now();
            if(work.version()!=command.version()) throw TicketingException.conflict("HANDLING_VERSION_CHANGED","跟进记录已变化，请刷新");
            String next=command.state();
            if ("RETRY".equals(next)) {
                if ("DONE".equals(work.state())) throw TicketingException.conflict("HANDLING_COMPLETE","处理已完成");
                next="QUEUED";
            } else if (!"DONE".equals(next) && "NO_ACTION".equals(action(closure,work.current(),now))) {
                throw TicketingException.conflict("HANDLING_NO_ACTION","订单已无待处理事项，请核对当前状态");
            }
            db.sql("""
                    UPDATE closure_impacted_orders SET state=?,assignee=?,opinion=?,version=version+1,
                       updated_at_utc=?,next_attempt_at_utc=?,last_error=NULL WHERE id=?
                    """).params(next,command.assignee(),command.opinion(),utc(now),utc(now),work.id()).update();
            var result=followup(closure,work(id,orderNo),now);
            record(admin,"CLOSURE_HANDLING",id+"/"+orderNo,closure.attraction(),command.opinion(),command.requestId(),
                    json.valueToTree(followup(closure,work,now)),content,result);
            return result;
        });
    }

    List<Long> dueClosures() {
        return db.sql("""
                SELECT c.id FROM attraction_closures c WHERE c.ends_at<=? AND c.reopened_at_utc IS NULL
                AND EXISTS (SELECT 1 FROM closure_events e WHERE e.closure_id=c.id AND e.event_kind='PUBLISHED')
                AND NOT EXISTS (SELECT 1 FROM closure_events e WHERE e.closure_id=c.id AND e.event_kind='ENDED')
                ORDER BY c.ends_at,c.id LIMIT 500
                """).param(restrictions.now().toLocalDateTime()).query(Long.class).list();
    }
    void finishClosure(long id) {
        tx.executeWithoutResult(status->{
            long site=stored(id).attraction();
            control(site,true);
            var closure=stored(id);
            var now=restrictions.now();
            if(closure.reopenedAt()!=null||closure.end().isAfter(now)) return;
            if(db.sql("SELECT COUNT(*) FROM closure_events WHERE closure_id=? AND event_kind='ENDED'")
                    .param(id).query(Long.class).single()>0) return;
            bump(site);
            // Effective end time is the restriction boundary, even if the scanner resumes after a restart.
            event(id,"ENDED","SYSTEM","closure-end-"+id,closure.end(),json.valueToTree(view(stored(id),now)));
        });
    }
    List<Long> dueHandling() {
        return db.sql("SELECT id FROM closure_impacted_orders WHERE state='QUEUED' AND next_attempt_at_utc<=? ORDER BY id LIMIT 500")
                .param(utc(restrictions.now())).query(Long.class).list();
    }
    void prepareHandling(long id) {
        tx.executeWithoutResult(status->{
            var row=db.sql("SELECT closure_id,order_no FROM closure_impacted_orders WHERE id=? AND state='QUEUED' FOR UPDATE")
                    .param(id).query((rs,i)->Map.entry(rs.getLong(1),rs.getString(2))).optional().orElse(null);
            if(row==null) return;
            var closure=stored(row.getKey());
            var work=work(row.getKey(),row.getValue());
            var now=restrictions.now();
            String state="NO_ACTION".equals(action(closure,work.current(),now))?"NO_ACTION":"PENDING";
            db.sql("UPDATE closure_impacted_orders SET state=?,version=version+1,updated_at_utc=?,last_error=NULL WHERE id=?")
                    .params(state,utc(now),id).update();
        });
    }
    void handlingFailed(long id,RuntimeException error) {
        db.sql("UPDATE closure_impacted_orders SET attempts=attempts+1,last_error=?,next_attempt_at_utc=? WHERE id=? AND state='QUEUED'")
                .params(error.getClass().getSimpleName(),utc(restrictions.now().plusSeconds(10)),id).update();
    }
}
