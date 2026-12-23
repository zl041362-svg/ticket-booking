package cn.edu.sunshine.ticketbooking.catalog;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.time.format.DateTimeParseException;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import cn.edu.sunshine.ticketbooking.auth.AccountService;
import cn.edu.sunshine.ticketbooking.auth.AccountService.Role;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import static cn.edu.sunshine.ticketbooking.api.TicketingInput.text;

@RestController
@RequestMapping("/api/v1/admin")
public class AdminCatalogController {
    private final AccountService accounts;
    private final AdminCatalogService admin;

    AdminCatalogController(AccountService accounts, AdminCatalogService admin) {
        this.accounts = accounts;
        this.admin = admin;
    }

    @PostMapping("/attractions")
    public ResponseEntity<AdminCatalogService.AttractionView> createAttraction(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @RequestBody JsonNode body) {
        AccountService.Principal principal = accounts.require(header, Role.ADMIN);
        var view = admin.createAttraction(principal, text(body, "requestId"), text(body, "code"),
                attractionInput(body));
        return ResponseEntity.status(view.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore()).body(view);
    }

    @PutMapping("/attractions/{attractionCode}")
    public ResponseEntity<AdminCatalogService.AttractionView> updateAttraction(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @PathVariable String attractionCode, @RequestBody JsonNode body) {
        AccountService.Principal principal = accounts.require(header, Role.ADMIN);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(admin.updateAttraction(principal, attractionCode, text(body, "requestId"),
                        attractionInput(body)));
    }

    @PostMapping("/sessions")
    public ResponseEntity<AdminCatalogService.SessionView> createSession(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @RequestBody JsonNode body) {
        AccountService.Principal principal = accounts.require(header, Role.ADMIN);
        var view = admin.createSession(principal, text(body, "requestId"), text(body, "sessionCode"),
                text(body, "attractionCode"), time(body, "startsAt"), time(body, "endsAt"),
                time(body, "salesCutoffAt"), integer(body, "capacity"), text(body, "reason"), initialTicketTypes(body));
        return ResponseEntity.status(view.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore()).body(view);
    }

    @PostMapping("/sessions/{sessionCode}/quota-adjustments")
    public ResponseEntity<AdminCatalogService.AdjustmentView> adjust(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @PathVariable String sessionCode, @RequestBody JsonNode body) {
        AccountService.Principal principal = accounts.require(header, Role.ADMIN);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(admin.adjust(principal, sessionCode, text(body, "requestId"),
                        integer(body, "newCapacity"), text(body, "reason")));
    }

    @PostMapping("/sessions/{sessionCode}/ticket-types")
    public ResponseEntity<AdminCatalogService.TicketTypeCreated> createTicketType(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @PathVariable String sessionCode, @RequestBody JsonNode body) {
        AccountService.Principal principal = accounts.require(header, Role.ADMIN);
        var view = admin.createTicketType(principal, sessionCode, text(body, "requestId"),
                text(body, "code"), text(body, "name"), integer(body, "unitPriceFen"),
                body.has("refundPolicyCode") ? null : text(body, "refundRule"),
                body.has("refundPolicyCode") ? text(body, "refundPolicyCode") : null);
        return ResponseEntity.status(view.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore()).body(view);
    }

    @PutMapping("/sessions/{sessionCode}/ticket-types/{ticketTypeCode}")
    public ResponseEntity<AdminCatalogService.TicketTypeUpdated> updateTicketType(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @PathVariable String sessionCode, @PathVariable String ticketTypeCode, @RequestBody JsonNode body) {
        AccountService.Principal principal = accounts.require(header, Role.ADMIN);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(admin.updateTicketType(principal, sessionCode, text(body, "requestId"), ticketTypeCode,
                        text(body, "name"), integer(body, "unitPriceFen"), body.has("refundPolicyCode") ? null : text(body, "refundRule"),
                body.has("refundPolicyCode") ? text(body, "refundPolicyCode") : null));
    }

    @PutMapping("/sessions/{sessionCode}/ticket-types/{ticketTypeCode}/refund-policy")
    public ResponseEntity<AdminCatalogService.RefundPolicyUpdated> updateRefundPolicy(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @PathVariable String sessionCode, @PathVariable String ticketTypeCode, @RequestBody JsonNode body) {
        AccountService.Principal principal = accounts.require(header, Role.ADMIN);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(admin.updateRefundPolicy(principal, sessionCode, text(body, "requestId"), ticketTypeCode,
                        text(body, "code")));
    }

    private static List<AdminCatalogService.InitialTicketType> initialTicketTypes(JsonNode body) {
        if (!body.has("ticketTypes")) return List.of();
        JsonNode values = body.path("ticketTypes");
        if (!values.isArray() || values.isEmpty()) {
            throw TicketingException.invalid("请至少设置一个初始票种");
        }
        List<AdminCatalogService.InitialTicketType> tickets = new ArrayList<>();
        for (JsonNode ticket : values) {
            tickets.add(new AdminCatalogService.InitialTicketType(text(ticket, "code"), text(ticket, "name"),
                    integer(ticket, "unitPriceFen"), text(ticket, "refundPolicyCode")));
        }
        return List.copyOf(tickets);
    }

    private static AdminCatalogService.AttractionInput attractionInput(JsonNode body) {
        return new AdminCatalogService.AttractionInput(text(body, "name"), text(body, "region"),
                text(body, "description"), text(body, "openingHours"), text(body, "notice"),
                text(body, "refundRule"));
    }

    private static OffsetDateTime time(JsonNode body, String field) {
        String value = text(body, field);
        try {
            return OffsetDateTime.parse(value);
        } catch (DateTimeParseException exception) {
            throw TicketingException.invalid(field + "必须为带偏移量的时间");
        }
    }

    private static int integer(JsonNode body, String field) {
        JsonNode value = body.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToInt()) {
            throw TicketingException.invalid(field + "必须为整数");
        }
        return value.intValue();
    }
}
