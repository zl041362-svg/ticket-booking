package cn.edu.sunshine.ticketbooking.report;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import cn.edu.sunshine.ticketbooking.api.TicketingInput;
import cn.edu.sunshine.ticketbooking.auth.AccountService;
import cn.edu.sunshine.ticketbooking.auth.AccountService.Role;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/reports")
public class ReportController {
    private final AccountService accounts;
    private final ReportService reports;

    ReportController(AccountService accounts, ReportService reports) {
        this.accounts = accounts;
        this.reports = reports;
    }

    @GetMapping
    ResponseEntity<ReportViews.Result> query(@RequestHeader(value = "Authorization", required = false) String auth,
            @RequestParam String mode, @RequestParam String date, @RequestParam String attractionCode,
            @RequestParam(required = false) String sessionCode, @RequestParam(defaultValue = "1") int page) {
        accounts.require(auth, Role.ADMIN);
        if (page < 1) {
            throw TicketingException.invalid("页码必须大于零");
        }
        ReportViews.Mode parsedMode;
        try {
            parsedMode = ReportViews.Mode.valueOf(mode);
        } catch (IllegalArgumentException error) {
            throw TicketingException.invalid("报表口径无效");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(reports.query(parsedMode, parseDate(date), attractionCode, sessionCode, page));
    }

    @PostMapping("/close")
    ResponseEntity<ReportViews.Result> close(@RequestHeader(value = "Authorization", required = false) String auth,
            @RequestBody JsonNode input) {
        var admin = accounts.require(auth, Role.ADMIN);
        String session = input.path("sessionCode").isMissingNode() || input.path("sessionCode").isNull()
                ? null : TicketingInput.text(input, "sessionCode");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(reports.close(parseDate(TicketingInput.text(input, "date")),
                        TicketingInput.text(input, "attractionCode"), session, admin.id()));
    }

    private static LocalDate parseDate(String raw) {
        if (raw.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
            try {
                LocalDate date = LocalDate.parse(raw);
                if (date.getYear() >= 1000 && date.getYear() <= 9998) {
                    return date;
                }
            } catch (DateTimeParseException ignored) {
                // Return the same validation error for invalid calendar dates.
            }
        }
        throw TicketingException.invalid("日期须为有效的 YYYY-MM-DD");
    }
}
