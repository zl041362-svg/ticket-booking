package cn.edu.sunshine.ticketbooking.order;

import cn.edu.sunshine.ticketbooking.auth.AccountService;
import cn.edu.sunshine.ticketbooking.auth.AccountService.Role;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import static cn.edu.sunshine.ticketbooking.api.TicketingInput.text;

@RestController
@RequestMapping("/api/v1/checker/redemptions")
public class TicketRedemptionController {
    private final AccountService accounts;
    private final TicketRedemptionService redemptions;

    TicketRedemptionController(AccountService accounts, TicketRedemptionService redemptions) {
        this.accounts = accounts;
        this.redemptions = redemptions;
    }

    @PostMapping("/preview")
    ResponseEntity<TicketRedemptionService.Preview> preview(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @RequestBody JsonNode body) {
        var checker = accounts.require(header, Role.CHECKER);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(redemptions.preview(checker, text(body, "ticketCode")));
    }

    @PostMapping("/confirm")
    ResponseEntity<TicketRedemptionService.Receipt> confirm(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @RequestBody JsonNode body) {
        var checker = accounts.require(header, Role.CHECKER);
        var result = redemptions.confirm(checker, text(body, "ticketCode"), text(body, "requestId"));
        return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore()).body(result);
    }

    @GetMapping("/by-request/{requestId}")
    ResponseEntity<TicketRedemptionService.Receipt> byRequest(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @PathVariable String requestId) {
        var checker = accounts.require(header, Role.CHECKER);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(redemptions.byRequest(checker, requestId));
    }
}
