package cn.edu.sunshine.ticketbooking.order;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

import cn.edu.sunshine.ticketbooking.admin.OperationLogService;
import cn.edu.sunshine.ticketbooking.admin.OperationLogService.Entry;
import cn.edu.sunshine.ticketbooking.api.TicketingException;
import cn.edu.sunshine.ticketbooking.auth.AccountService.Principal;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import cn.edu.sunshine.ticketbooking.report.ReportWriteGate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static cn.edu.sunshine.ticketbooking.order.TicketOrderRepository.TICKETING_ZONE;

/**
 * 退票申请、查询与审核。批准只做阶段一（订单落 REFUNDING 并返回 202），退款执行由扫描器负责。
 * 锁顺序：游客申请为账号 → 订单 → 票；管理员审核为订单 → 申请行。
 */
@Service
class RefundApplicationService {
    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final int MAX_REASON = 255;

    private final JdbcClient jdbc;
    private final TicketOrderRepository orders;
    private final OperationLogService logs;
    private final ObjectMapper json;
    private final Clock clock;
    private final ReportWriteGate reportWriteGate;

    RefundApplicationService(JdbcClient jdbc, TicketOrderRepository orders, OperationLogService logs,
                            ObjectMapper json, Clock clock, ReportWriteGate reportWriteGate) {
        this.jdbc = jdbc;
        this.orders = orders;
        this.logs = logs;
        this.json = json;
        this.clock = clock;
        this.reportWriteGate = reportWriteGate;
    }

    // ---------- 游客 ----------

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RefundViews.Application apply(long accountId, String orderNo, String requestId, String rawReason) {
        reportWriteGate.enterWriter();
        String reqId = requireRequestId(requestId);
        String reason = optionalReason(rawReason);
        if (!orders.lockTourist(accountId)) {
            throw new TicketingException(HttpStatus.FORBIDDEN, "FORBIDDEN", "仅游客可申请退票");
        }
        TicketOrderRepository.LockedOrder locked = orders.lockForTourist(accountId, orderNo)
                .orElseThrow(() -> TicketingException.notFound("订单不存在"));
        TicketOrder order = locked.order();

        Optional<ApplicationRow> prior = findApplicationByRequest(accountId, reqId);
        if (prior.isPresent()) {
            ApplicationRow saved = prior.get();
            if (saved.orderId() != locked.id() || !sameReason(reason, saved.applyReason())) {
                throw TicketingException.conflict("REQUEST_CONFLICT", "该请求标识已用于其他退票申请内容");
            }
            return applicationView(saved, true);
        }

        switch (order.status()) {
            case "REFUND_REVIEWING" -> throw TicketingException.conflict("REFUND_ALREADY_PENDING",
                    openApplicationHint(locked.id()));
            case "REFUNDING" -> throw TicketingException.conflict("REFUND_IN_PROGRESS",
                    "该订单退款正在办理，不能重复申请");
            case "REFUNDED" -> throw TicketingException.conflict("REFUND_ALREADY_SETTLED",
                    "该订单已退款完成");
            case "PAID" -> { }
            default -> throw TicketingException.conflict("ORDER_NOT_PAID", "订单当前状态不可申请退票");
        }

        String policyCode = order.refundPolicy().code();
        if (RefundPolicy.LEGACY_UNSPECIFIED.equals(policyCode)) {
            throw TicketingException.conflict("REFUND_POLICY_MISSING",
                    "该订单成交时没有可识别的结构化退票策略，无法自动判定");
        }
        if (RefundPolicy.NO_REFUND.equals(policyCode)) {
            throw TicketingException.conflict("REFUND_POLICY_DENIED", "该订单按成交退票规则不可退");
        }

        List<TicketRow> tickets = lockTickets(locked.id());
        if (tickets.size() != order.quantity()) {
            throw new IllegalStateException("电子票数量与订单不一致");
        }
        if (tickets.stream().anyMatch(ticket -> !"UNUSED".equals(ticket.status()))) {
            throw TicketingException.conflict("TICKET_ALREADY_USED", "订单中有已核销票，不能整单退票");
        }

        Instant appliedAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
        if (!appliedAt.isBefore(order.startsAt().toInstant())) {
            throw TicketingException.conflict("SESSION_STARTED", "场次已开始，不能申请整单退票");
        }

        int attemptNo = nextAttemptNo(locked.id());
        String refundNo = "RA-" + code();
        jdbc.sql("""
                INSERT INTO refund_requests (
                    refund_no, order_id, account_id, request_id, status, attempt_no, applied_at_utc, apply_reason
                ) VALUES (
                    :refundNo, :orderId, :accountId, :requestId, 'PENDING_REVIEW', :attemptNo, :appliedAt, :reason
                )
                """)
                .param("refundNo", refundNo)
                .param("orderId", locked.id())
                .param("accountId", accountId)
                .param("requestId", reqId)
                .param("attemptNo", attemptNo)
                .param("appliedAt", LocalDateTime.ofInstant(appliedAt, ZoneOffset.UTC))
                .param("reason", reason)
                .update();
        orders.markRefundReviewing(locked.id());
        orders.recordTransition(locked.id(), "REFUND_REVIEW_STARTED", "PAID", "REFUND_REVIEWING",
                LocalDateTime.ofInstant(appliedAt, ZoneOffset.UTC), "account:" + accountId, reqId, refundNo, null);
        return applicationView(findByRefundNo(refundNo, accountId)
                .orElseThrow(() -> new IllegalStateException("退票申请写入后无法读取")), false);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RefundViews.OrderRefund touristView(long accountId, String orderNo) {
        TicketOrder order = orders.findForTourist(accountId, orderNo)
                .orElseThrow(() -> TicketingException.notFound("订单不存在"));
        long orderId = orders.idForTourist(accountId, orderNo)
                .orElseThrow(() -> TicketingException.notFound("订单不存在"));
        List<ApplicationRow> rows = applicationsForOrder(orderId);
        RefundViews.Application latest = rows.isEmpty() ? null
                : applicationView(rows.get(rows.size() - 1), false);
        List<RefundViews.History> history = rows.stream()
                .map(row -> new RefundViews.History(row.refundNo(), row.status(), row.attemptNo(), row.applyReason()))
                .toList();
        return new RefundViews.OrderRefund(order.orderNo(), order.status(), order.useState(), order.refundedAt(),
                latest, history);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RefundViews.Application byRequest(long accountId, String requestId) {
        String reqId = requireRequestId(requestId);
        return findApplicationByRequest(accountId, reqId)
                .map(row -> applicationView(row, false))
                .orElseThrow(() -> TicketingException.notFound("未找到该请求的退票申请"));
    }

    // ---------- 管理员 ----------

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RefundViews.ListPage list(Principal admin, String status, String requestId, String fromText,
                                     String toText, int limit, int offset) {
        int pageSize = requireLimit(limit);
        requireOffset(offset);
        String normalizedStatus = status == null || status.isBlank() ? "PENDING_REVIEW"
                : status.trim().toUpperCase(Locale.ROOT);
        if (!List.of("PENDING_REVIEW", "APPROVED", "SUCCEEDED", "FAILED", "REJECTED", "ALL")
                .contains(normalizedStatus)) {
            throw TicketingException.invalid("退票申请状态无效");
        }

        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> arguments = new ArrayList<>();
        if (requestId != null && !requestId.isBlank()) {
            // 审核请求标识精确找回：按当前管理员，且不套用默认待审过滤。
            where.append(" AND r.review_request_id = ? AND r.reviewed_by_account_id = ?");
            arguments.add(requestId.trim());
            arguments.add(admin.id());
        } else {
            if (!"ALL".equals(normalizedStatus)) {
                where.append(" AND r.status = ?");
                arguments.add(normalizedStatus);
            }
            LocalDateTime from = parseTime(fromText, "查询起始时间无效");
            LocalDateTime to = parseTime(toText, "查询结束时间无效");
            if (from != null && to != null && !from.isBefore(to)) {
                throw TicketingException.invalid("查询时间范围无效");
            }
            if (from != null) {
                where.append(" AND r.applied_at_utc >= ?");
                arguments.add(from);
            }
            if (to != null) {
                where.append(" AND r.applied_at_utc < ?");
                arguments.add(to);
            }
        }

        String fromClause = """
                FROM refund_requests r
                JOIN ticket_orders o ON o.id = r.order_id
                JOIN accounts a ON a.id = r.account_id
                """ + where;
        long total = bind(jdbc.sql("SELECT COUNT(*) " + fromClause), arguments)
                .query(Long.class).single();
        List<Object> pageArguments = new ArrayList<>(arguments);
        pageArguments.add(pageSize);
        pageArguments.add(offset);
        List<RefundViews.ListItem> items = bind(jdbc.sql("""
                SELECT r.refund_no, o.order_no, o.session_code, a.username AS applicant, r.status, r.attempt_no,
                       r.applied_at_utc, r.apply_reason, o.quantity, o.total_price_fen, o.refund_policy_code,
                       o.status AS order_status
                """ + fromClause + " ORDER BY r.applied_at_utc DESC, r.id DESC LIMIT ? OFFSET ?"), pageArguments)
                .query((row, index) -> new RefundViews.ListItem(row.getString("refund_no"),
                        row.getString("order_no"), row.getString("session_code"), row.getString("applicant"),
                        row.getString("status"), row.getInt("attempt_no"),
                        utcToBeijing(row.getObject("applied_at_utc", LocalDateTime.class)),
                        row.getString("apply_reason"), row.getInt("quantity"),
                        row.getLong("total_price_fen"), row.getString("refund_policy_code"),
                        row.getString("order_status")))
                .list();
        return new RefundViews.ListPage(items, total, pageSize, offset);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RefundViews.Detail detail(String refundNo) {
        ApplicationRow row = findByRefundNo(refundNo, null)
                .orElseThrow(() -> TicketingException.notFound("退票申请不存在"));
        Quota quota = quota(row.sessionId());
        List<RefundViews.TicketView> tickets = jdbc.sql("""
                SELECT ordinal, ticket_code, status FROM electronic_tickets
                WHERE order_id = :orderId ORDER BY ordinal
                """).param("orderId", row.orderId())
                .query((result, index) -> new RefundViews.TicketView(result.getInt("ordinal"),
                        result.getString("ticket_code"), result.getString("status")))
                .list();
        RefundViews.SessionView session = new RefundViews.SessionView(row.sessionCode(),
                ticketingTime(row.startsAt()),
                ticketingTime(row.endsAt()),
                ticketingTime(row.salesCutoffAt()),
                new RefundViews.QuotaView(quota.capacity(), quota.available(), quota.reserved(), quota.sold()));
        RefundViews.AmountView amount = new RefundViews.AmountView(row.unitPriceFen(), row.quantity(),
                row.totalPriceFen(), row.totalPriceFen());
        return new RefundViews.Detail(row.refundNo(), row.orderNo(), row.orderStatus(),
                TicketOrder.useStateOf(row.orderStatus()), row.status(), row.attemptNo(),
                new RefundViews.Applicant(row.accountId(), row.applicantUsername()),
                utcToBeijing(row.appliedAtUtc()), row.applyReason(), RefundPolicyView.snapshot(row.policyCode()),
                row.refundRule(), session, amount, tickets, review(row), processing(row), refund(row));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RefundViews.Approval approve(Principal admin, String refundNo, String requestId, String rawReason) {
        reportWriteGate.enterWriter();
        String reqId = requireRequestId(requestId);
        String reason = optionalReason(rawReason);
        Optional<Entry> prior = logs.find(admin.id(), reqId);
        if (prior.isPresent()) {
            Entry entry = prior.get();
            requireSameDecision(entry, "REFUND_APPROVED", refundNo, reason);
            return approvalFromLog(entry);
        }

        ApplicationRef application = applicationRef(refundNo);
        TicketOrderRepository.LockedOrder locked = orders.lockById(application.orderId())
                .orElseThrow(() -> TicketingException.notFound("订单不存在"));
        LockedApplication current = lockApplication(application.id());
        requirePending(current, locked.order());

        LocalDateTime reviewedAt = nowUtc();
        jdbc.sql("""
                UPDATE refund_requests
                SET status = 'APPROVED', reviewed_by_account_id = :adminId, reviewed_at_utc = :reviewedAt,
                    review_request_id = :requestId, review_reason = :reason, processing_state = 'PENDING'
                WHERE id = :id AND status = 'PENDING_REVIEW'
                """)
                .param("adminId", admin.id()).param("reviewedAt", reviewedAt).param("requestId", reqId)
                .param("reason", reason).param("id", current.id()).update();
        orders.markRefunding(locked.id());
        orders.recordTransition(locked.id(), "REFUND_APPROVED", "REFUND_REVIEWING", "REFUNDING",
                reviewedAt, "account:" + admin.id(), reqId, refundNo, null);

        RefundViews.Review review = new RefundViews.Review(admin.username(), utcToBeijing(reviewedAt),
                "APPROVED", reason);
        RefundViews.Processing processing = new RefundViews.Processing("PENDING", 0, null, null, true);
        ObjectNode after = approvalJson(refundNo, locked.order().orderNo(), review, processing, reason);
        append(admin, "REFUND_APPROVED", refundNo, reason, reqId, applicationBefore(current), after);
        return new RefundViews.Approval(refundNo, locked.order().orderNo(), "REFUNDING", "APPROVED",
                review, processing, false);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RefundViews.Rejection reject(Principal admin, String refundNo, String requestId, String rawReason) {
        reportWriteGate.enterWriter();
        String reqId = requireRequestId(requestId);
        String reason = requireReason(rawReason);
        Optional<Entry> prior = logs.find(admin.id(), reqId);
        if (prior.isPresent()) {
            Entry entry = prior.get();
            requireSameDecision(entry, "REFUND_REJECTED", refundNo, reason);
            return rejectionFromLog(entry);
        }

        ApplicationRef application = applicationRef(refundNo);
        TicketOrderRepository.LockedOrder locked = orders.lockById(application.orderId())
                .orElseThrow(() -> TicketingException.notFound("订单不存在"));
        LockedApplication current = lockApplication(application.id());
        requirePending(current, locked.order());

        LocalDateTime reviewedAt = nowUtc();
        jdbc.sql("""
                UPDATE refund_requests
                SET status = 'REJECTED', reviewed_by_account_id = :adminId, reviewed_at_utc = :reviewedAt,
                    review_request_id = :requestId, review_reason = :reason
                WHERE id = :id AND status = 'PENDING_REVIEW'
                """)
                .param("adminId", admin.id()).param("reviewedAt", reviewedAt).param("requestId", reqId)
                .param("reason", reason).param("id", current.id()).update();
        orders.markPaidFromReview(locked.id());
        orders.recordTransition(locked.id(), "REFUND_REJECTED", "REFUND_REVIEWING", "PAID",
                reviewedAt, "account:" + admin.id(), reqId, refundNo, null);

        RefundViews.Review review = new RefundViews.Review(admin.username(), utcToBeijing(reviewedAt),
                "REJECTED", reason);
        ObjectNode after = rejectionJson(refundNo, locked.order().orderNo(), review, reason);
        append(admin, "REFUND_REJECTED", refundNo, reason, reqId, applicationBefore(current), after);
        return new RefundViews.Rejection(refundNo, locked.order().orderNo(), "PAID", "REJECTED", review, false);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RefundViews.TaskPage tasks(String state, int limit, int offset) {
        int pageSize = requireLimit(limit);
        requireOffset(offset);
        String normalized = state == null || state.isBlank() ? "REFUNDING"
                : state.trim().toUpperCase(Locale.ROOT);
        String filter = switch (normalized) {
            case "REFUNDING" -> " WHERE o.status = 'REFUNDING' AND r.status = 'APPROVED'";
            case "FAILED" -> " WHERE r.status = 'FAILED'";
            case "SETTLED" -> " WHERE r.status = 'SUCCEEDED'";
            case "ALL" -> "";
            default -> throw TicketingException.invalid("退款任务状态无效");
        };
        long total = jdbc.sql("""
                SELECT COUNT(*) FROM refund_requests r JOIN ticket_orders o ON o.id = r.order_id%s
                """.formatted(filter)).query(Long.class).single();
        List<RefundViews.TaskItem> items = jdbc.sql("""
                SELECT r.refund_no, o.order_no, o.status AS order_status, r.status, r.processing_state,
                       r.attempt_count, r.last_attempt_at_utc, r.last_error_code, r.reviewed_at_utc
                FROM refund_requests r JOIN ticket_orders o ON o.id = r.order_id%s
                ORDER BY r.id DESC LIMIT :limit OFFSET :offset
                """.formatted(filter))
                .param("limit", pageSize).param("offset", offset)
                .query((row, index) -> new RefundViews.TaskItem(row.getString("refund_no"),
                        row.getString("order_no"), row.getString("order_status"), row.getString("status"),
                        new RefundViews.Processing(row.getString("processing_state"),
                                row.getInt("attempt_count"),
                                utcToBeijing(row.getObject("last_attempt_at_utc", LocalDateTime.class)),
                                row.getString("last_error_code"),
                                "REFUNDING".equals(row.getString("order_status"))
                                        && "APPROVED".equals(row.getString("status"))),
                        utcToBeijing(row.getObject("reviewed_at_utc", LocalDateTime.class))))
                .list();
        return new RefundViews.TaskPage(items, total, pageSize, offset);
    }

    // ---------- 内部 ----------

    private void requirePending(LockedApplication current, TicketOrder order) {
        if (!"PENDING_REVIEW".equals(current.status()) || !"REFUND_REVIEWING".equals(order.status())) {
            throw TicketingException.conflict("REFUND_REQUEST_NOT_PENDING", "该申请已处理完毕");
        }
    }

    private void requireSameDecision(Entry entry, String action, String refundNo, String reason) {
        JsonNode saved = read(entry.afterJson());
        JsonNode content = saved == null ? null : saved.path("content");
        boolean reasonMatches = content != null
                && Objects.equals(textOrNull(content.path("reason")), reason);
        if (!action.equals(entry.action()) || !refundNo.equals(entry.entityRef())
                || content == null || !refundNo.equals(content.path("refundNo").asText()) || !reasonMatches) {
            throw TicketingException.conflict("REQUEST_CONFLICT", "该请求标识已用于其他审核内容");
        }
    }

    private RefundViews.Approval approvalFromLog(Entry entry) {
        JsonNode saved = read(entry.afterJson());
        JsonNode review = saved.path("review");
        JsonNode processing = saved.path("processing");
        return new RefundViews.Approval(saved.path("refundNo").asText(), saved.path("orderNo").asText(),
                saved.path("orderStatus").asText(), saved.path("status").asText(),
                new RefundViews.Review(review.path("reviewedBy").asText(),
                        OffsetDateTime.parse(review.path("reviewedAt").asText()),
                        review.path("decision").asText(), textOrNull(review.path("reason"))),
                new RefundViews.Processing(processing.path("state").asText(),
                        processing.path("attemptCount").asInt(),
                        processing.hasNonNull("lastAttemptAt")
                                ? OffsetDateTime.parse(processing.path("lastAttemptAt").asText()) : null,
                        textOrNull(processing.path("lastErrorCode")),
                        processing.path("resumable").asBoolean(true)),
                true);
    }

    private RefundViews.Rejection rejectionFromLog(Entry entry) {
        JsonNode saved = read(entry.afterJson());
        JsonNode review = saved.path("review");
        return new RefundViews.Rejection(saved.path("refundNo").asText(), saved.path("orderNo").asText(),
                saved.path("orderStatus").asText(), saved.path("status").asText(),
                new RefundViews.Review(review.path("reviewedBy").asText(),
                        OffsetDateTime.parse(review.path("reviewedAt").asText()),
                        review.path("decision").asText(), textOrNull(review.path("reason"))),
                true);
    }

    private ObjectNode approvalJson(String refundNo, String orderNo, RefundViews.Review review,
                                    RefundViews.Processing processing, String reason) {
        ObjectNode node = json.createObjectNode();
        node.put("refundNo", refundNo);
        node.put("orderNo", orderNo);
        node.put("orderStatus", "REFUNDING");
        node.put("status", "APPROVED");
        node.set("review", reviewJson(review));
        node.set("processing", processingJson(processing));
        node.put("replayed", false);
        ObjectNode content = node.putObject("content");
        content.put("refundNo", refundNo);
        content.put("reason", reason);
        return node;
    }

    private ObjectNode rejectionJson(String refundNo, String orderNo, RefundViews.Review review, String reason) {
        ObjectNode node = json.createObjectNode();
        node.put("refundNo", refundNo);
        node.put("orderNo", orderNo);
        node.put("orderStatus", "PAID");
        node.put("status", "REJECTED");
        node.set("review", reviewJson(review));
        node.put("replayed", false);
        ObjectNode content = node.putObject("content");
        content.put("refundNo", refundNo);
        content.put("reason", reason);
        return node;
    }

    private ObjectNode reviewJson(RefundViews.Review review) {
        ObjectNode node = json.createObjectNode();
        node.put("reviewedBy", review.reviewedBy());
        node.put("reviewedAt", review.reviewedAt() == null ? null : review.reviewedAt().format(
                java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX")));
        node.put("decision", review.decision());
        node.put("reason", review.reason());
        return node;
    }

    private ObjectNode processingJson(RefundViews.Processing processing) {
        ObjectNode node = json.createObjectNode();
        node.put("state", processing.state());
        node.put("attemptCount", processing.attemptCount());
        node.put("lastAttemptAt", processing.lastAttemptAt() == null ? null
                : processing.lastAttemptAt().format(
                        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX")));
        node.put("lastErrorCode", processing.lastErrorCode());
        node.put("resumable", processing.resumable());
        return node;
    }

    private ObjectNode applicationBefore(LockedApplication application) {
        ObjectNode node = json.createObjectNode();
        node.put("status", application.status());
        node.put("attemptNo", application.attemptNo());
        return node;
    }

    private void append(Principal admin, String action, String refundNo, String reason, String requestId,
                        ObjectNode before, ObjectNode after) {
        try {
            logs.append(admin, action, "REFUND_APPLICATION", refundNo, null, reason, requestId, before, after);
        } catch (org.springframework.dao.DuplicateKeyException exception) {
            throw TicketingException.conflict("REQUEST_CONFLICT", "该请求标识已用于其他操作");
        }
    }

    private RefundViews.Application applicationView(ApplicationRow row, boolean replayed) {
        return new RefundViews.Application(row.refundNo(), row.orderNo(), row.orderStatus(), row.status(),
                row.attemptNo(), utcToBeijing(row.appliedAtUtc()), row.applyReason(),
                RefundPolicyView.snapshot(row.policyCode()), review(row), processing(row), refund(row), replayed);
    }

    private RefundViews.Review review(ApplicationRow row) {
        if ("PENDING_REVIEW".equals(row.status())) {
            return new RefundViews.Review(null, null, null, null);
        }
        String decision = "REJECTED".equals(row.status()) ? "REJECTED" : "APPROVED";
        return new RefundViews.Review(row.reviewerUsername(), utcToBeijing(row.reviewedAtUtc()), decision,
                row.reviewReason());
    }

    private RefundViews.Processing processing(ApplicationRow row) {
        if (row.processingState() == null) {
            return null;
        }
        boolean resumable = "APPROVED".equals(row.status()) && "REFUNDING".equals(row.orderStatus());
        return new RefundViews.Processing(row.processingState(), row.attemptCount(),
                utcToBeijing(row.lastAttemptAtUtc()), row.lastErrorCode(), resumable);
    }

    private RefundViews.RefundView refund(ApplicationRow row) {
        if (row.txnNo() == null) {
            return null;
        }
        return new RefundViews.RefundView(row.txnNo(), row.txnAmountFen(), row.txnTicketCount(),
                utcToBeijing(row.txnRefundedAtUtc()),
                new RefundViews.OperatorView(row.txnOperatorId(), row.txnOperatorUsername(), "ADMIN"));
    }

    private List<TicketRow> lockTickets(long orderId) {
        return jdbc.sql("""
                SELECT id, status FROM electronic_tickets WHERE order_id = :orderId ORDER BY id FOR UPDATE
                """).param("orderId", orderId)
                .query((row, index) -> new TicketRow(row.getLong("id"), row.getString("status")))
                .list();
    }

    private int nextAttemptNo(long orderId) {
        Integer max = jdbc.sql("SELECT COALESCE(MAX(attempt_no), 0) FROM refund_requests WHERE order_id = :orderId")
                .param("orderId", orderId).query(Integer.class).single();
        return (max == null ? 0 : max) + 1;
    }

    private String openApplicationHint(long orderId) {
        String refundNo = jdbc.sql("""
                SELECT refund_no FROM refund_requests WHERE order_id = :orderId AND status = 'PENDING_REVIEW'
                """).param("orderId", orderId).query(String.class).optional().orElse(null);
        return refundNo == null ? "该订单已有正在审核的退票申请" : "该订单已有正在审核的退票申请：" + refundNo;
    }

    private Optional<ApplicationRow> findApplicationByRequest(long accountId, String requestId) {
        return jdbc.sql(APPLICATION_COLUMNS + """
                WHERE r.account_id = :accountId AND r.request_id = :requestId
                """).param("accountId", accountId).param("requestId", requestId)
                .query(RefundApplicationService::mapApplication).optional();
    }

    private Optional<ApplicationRow> findByRefundNo(String refundNo, Long accountId) {
        String condition = accountId == null ? " WHERE r.refund_no = :refundNo"
                : " WHERE r.refund_no = :refundNo AND r.account_id = :accountId";
        var spec = jdbc.sql(APPLICATION_COLUMNS + condition).param("refundNo", refundNo);
        if (accountId != null) {
            spec = spec.param("accountId", accountId);
        }
        return spec.query(RefundApplicationService::mapApplication).optional();
    }

    private List<ApplicationRow> applicationsForOrder(long orderId) {
        return jdbc.sql(APPLICATION_COLUMNS + " WHERE r.order_id = :orderId ORDER BY r.attempt_no")
                .param("orderId", orderId)
                .query(RefundApplicationService::mapApplication).list();
    }

    private ApplicationRef applicationRef(String refundNo) {
        return jdbc.sql("""
                SELECT id, order_id, status FROM refund_requests WHERE refund_no = :refundNo
                """).param("refundNo", refundNo)
                .query((row, index) -> new ApplicationRef(row.getLong("id"), row.getLong("order_id"),
                        row.getString("status")))
                .optional().orElseThrow(() -> TicketingException.notFound("退票申请不存在"));
    }

    private LockedApplication lockApplication(long id) {
        return jdbc.sql("""
                SELECT id, status, attempt_no FROM refund_requests WHERE id = :id FOR UPDATE
                """).param("id", id)
                .query((row, index) -> new LockedApplication(row.getLong("id"), row.getString("status"),
                        row.getInt("attempt_no")))
                .optional()
                .orElseThrow(() -> TicketingException.notFound("退票申请不存在"));
    }

    private Quota quota(long sessionId) {
        return jdbc.sql("""
                SELECT capacity, reserved_count, sold_count FROM visit_sessions WHERE id = :id
                """).param("id", sessionId)
                .query((row, index) -> new Quota(row.getInt("capacity"), row.getInt("reserved_count"),
                        row.getInt("sold_count")))
                .optional().orElseThrow(() -> new IllegalStateException("订单关联的场次不存在"));
    }

    private static int requireLimit(int limit) {
        if (limit < 1 || limit > 200) {
            throw TicketingException.invalid("limit 必须在 1 到 200 之间");
        }
        return limit;
    }

    private static void requireOffset(int offset) {
        if (offset < 0) {
            throw TicketingException.invalid("offset 不能为负");
        }
    }

    private static LocalDateTime parseTime(String text, String message) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.ofInstant(OffsetDateTime.parse(text).toInstant(), ZoneOffset.UTC);
        } catch (java.time.format.DateTimeParseException exception) {
            throw TicketingException.invalid(message);
        }
    }

    private static JdbcClient.StatementSpec bind(JdbcClient.StatementSpec spec, List<Object> arguments) {
        JdbcClient.StatementSpec bound = spec;
        for (Object argument : arguments) {
            bound = bound.param(argument);
        }
        return bound;
    }

    private static String requireRequestId(String requestId) {
        if (requestId == null || !REQUEST_ID.matcher(requestId).matches()) {
            throw TicketingException.invalid("请求标识格式无效");
        }
        return requestId;
    }

    private static String optionalReason(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.strip();
        if (value.isEmpty()) {
            return null;
        }
        if (value.length() > MAX_REASON) {
            throw TicketingException.invalid("退票原因不能超过 255 个字符");
        }
        return value;
    }

    private static String requireReason(String raw) {
        String value = optionalReason(raw);
        if (value == null) {
            throw TicketingException.invalid("驳回原因不能为空");
        }
        return value;
    }

    /** 规范化：去首尾空白、连续空白折叠为单个空格、拉丁字母转小写；空串按 null。 */
    static String normalizeReason(String reason) {
        if (reason == null) {
            return null;
        }
        String value = reason.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
        return value.isEmpty() ? null : value;
    }

    private static boolean sameReason(String left, String right) {
        return Objects.equals(normalizeReason(left), normalizeReason(right));
    }

    private static String textOrNull(JsonNode node) {
        return node == null || node.isNull() || node.isMissingNode() ? null : node.asText();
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

    private LocalDateTime nowUtc() {
        return LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
    }

    /** 业务日期列（场次起止、售票截止、订单快照）存北京时间本地值：只附加 +08:00，不做时区换算。 */
    private static OffsetDateTime ticketingTime(LocalDateTime beijingLocal) {
        return beijingLocal == null ? null
                : beijingLocal.atZone(TICKETING_ZONE).toOffsetDateTime();
    }

    /** 审计列（*_utc）存 UTC：换算成北京时间展示。 */
    private static OffsetDateTime utcToBeijing(LocalDateTime utc) {
        return utc == null ? null
                : utc.atOffset(ZoneOffset.UTC).atZoneSameInstant(TICKETING_ZONE).toOffsetDateTime();
    }

    private static String code() {
        return UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
    }

    private static ApplicationRow mapApplication(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        return new ApplicationRow(row.getLong("id"), row.getLong("order_id"), row.getLong("account_id"),
                row.getString("refund_no"), row.getString("order_no"), row.getString("order_status"),
                row.getString("status"), row.getInt("attempt_no"),
                row.getObject("applied_at_utc", LocalDateTime.class), row.getString("apply_reason"),
                row.getString("refund_policy_code"), row.getString("applicant_username"),
                row.getString("reviewer_username"), row.getObject("reviewed_at_utc", LocalDateTime.class),
                row.getString("review_reason"), row.getString("processing_state"), row.getInt("attempt_count"),
                row.getObject("last_attempt_at_utc", LocalDateTime.class), row.getString("last_error_code"),
                row.getObject("refunded_at_utc", LocalDateTime.class), row.getString("txn_no"),
                row.getObject("txn_amount", Long.class), row.getObject("txn_tickets", Integer.class),
                row.getObject("txn_refunded_at", LocalDateTime.class), row.getObject("txn_operator_id", Long.class),
                row.getString("txn_operator_username"), row.getString("refund_rule"),
                row.getString("session_code"), row.getObject("starts_at", LocalDateTime.class),
                row.getObject("ends_at", LocalDateTime.class),
                row.getObject("sales_cutoff_at", LocalDateTime.class), row.getLong("session_id"),
                row.getInt("unit_price_fen"), row.getInt("quantity"), row.getLong("total_price_fen"));
    }

    private static final String APPLICATION_COLUMNS = """
            SELECT r.id, r.order_id, r.account_id, r.refund_no, r.status, r.attempt_no, r.applied_at_utc,
                   r.apply_reason, r.reviewed_at_utc, r.review_reason, r.processing_state, r.attempt_count,
                   r.last_attempt_at_utc, r.last_error_code,
                   o.order_no, o.status AS order_status, o.refund_policy_code, o.refund_rule, o.unit_price_fen,
                   o.quantity, o.total_price_fen, o.session_code, o.session_id, o.starts_at, o.ends_at,
                   o.sales_cutoff_at, o.refunded_at_utc,
                   a.username AS applicant_username, rv.username AS reviewer_username,
                   t.refund_no AS txn_no, t.amount_fen AS txn_amount, t.ticket_count AS txn_tickets,
                   t.refunded_at_utc AS txn_refunded_at, t.operator_account_id AS txn_operator_id,
                   t.operator_username AS txn_operator_username
            FROM refund_requests r
            JOIN ticket_orders o ON o.id = r.order_id
            JOIN accounts a ON a.id = r.account_id
            LEFT JOIN accounts rv ON rv.id = r.reviewed_by_account_id
            LEFT JOIN refund_transactions t ON t.refund_request_id = r.id
            """;

    record ApplicationRow(long id, long orderId, long accountId, String refundNo, String orderNo,
                          String orderStatus, String status, int attemptNo, LocalDateTime appliedAtUtc,
                          String applyReason, String policyCode, String applicantUsername, String reviewerUsername,
                          LocalDateTime reviewedAtUtc, String reviewReason, String processingState,
                          int attemptCount, LocalDateTime lastAttemptAtUtc, String lastErrorCode,
                          LocalDateTime refundedAtUtc, String txnNo, Long txnAmountFen, Integer txnTicketCount,
                          LocalDateTime txnRefundedAtUtc, Long txnOperatorId, String txnOperatorUsername,
                          String refundRule, String sessionCode, LocalDateTime startsAt, LocalDateTime endsAt,
                          LocalDateTime salesCutoffAt, long sessionId, int unitPriceFen, int quantity,
                          long totalPriceFen) { }

    record TicketRow(long id, String status) { }

    record Quota(int capacity, int reserved, int sold) {
        int available() {
            return capacity - reserved - sold;
        }
    }

    record ApplicationRef(long id, long orderId, String status) { }

    record LockedApplication(long id, String status, int attemptNo) { }
}
