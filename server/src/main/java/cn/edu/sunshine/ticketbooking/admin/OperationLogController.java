package cn.edu.sunshine.ticketbooking.admin;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Set;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import cn.edu.sunshine.ticketbooking.auth.AccountService;
import cn.edu.sunshine.ticketbooking.auth.AccountService.Role;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/operation-logs")
public class OperationLogController {
    private static final Set<String> ENTITY_TYPES = Set.of(
            "ATTRACTION", "VISIT_SESSION", "SESSION_BATCH", "TICKET_TYPE", "CHECKER_ACCOUNT");

    private final AccountService accounts;
    private final OperationLogService logs;

    OperationLogController(AccountService accounts, OperationLogService logs) {
        this.accounts = accounts;
        this.logs = logs;
    }

    @GetMapping
    public ResponseEntity<OperationLogService.Page> search(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @RequestParam(required = false) String entityType,
            @RequestParam(required = false) String entityRef,
            @RequestParam(required = false) String attractionCode,
            @RequestParam(required = false) String actor,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "0") int offset) {
        accounts.require(header, Role.ADMIN);
        if (entityType != null && !ENTITY_TYPES.contains(entityType)) {
            throw TicketingException.invalid("实体类型无效");
        }
        if (limit < 1 || limit > 200) {
            throw TicketingException.invalid("每页数量必须在 1 到 200 之间");
        }
        if (offset < 0) {
            throw TicketingException.invalid("偏移量不能为负");
        }
        LocalDateTime fromTime = time(from, "查询起始时间无效");
        LocalDateTime toTime = time(to, "查询结束时间无效");
        if (fromTime != null && toTime != null && !fromTime.isBefore(toTime)) {
            throw TicketingException.invalid("查询时间范围无效");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(logs.search(new OperationLogService.Search(entityType, entityRef, attractionCode,
                        actor, fromTime, toTime, limit, offset)));
    }

    private static LocalDateTime time(String value, String detail) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(value).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
        } catch (DateTimeParseException exception) {
            throw TicketingException.invalid(detail);
        }
    }
}
