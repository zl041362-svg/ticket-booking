package cn.edu.sunshine.ticketbooking.admin;

import java.util.ArrayList;
import java.util.List;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import cn.edu.sunshine.ticketbooking.auth.AccountService;
import cn.edu.sunshine.ticketbooking.auth.AccountService.Role;
import cn.edu.sunshine.ticketbooking.auth.CheckerAccountService;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import static cn.edu.sunshine.ticketbooking.api.TicketingInput.text;

@RestController
@RequestMapping("/api/v1/admin/checkers")
public class AdminCheckerController {
    private final AccountService accounts;
    private final CheckerAccountService checkers;

    AdminCheckerController(AccountService accounts, CheckerAccountService checkers) {
        this.accounts = accounts;
        this.checkers = checkers;
    }

    @PostMapping
    public ResponseEntity<CheckerAccountService.Created> create(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @RequestBody JsonNode body) {
        AccountService.Principal principal = accounts.require(header, Role.ADMIN);
        if (body.has("role")) {
            throw TicketingException.invalid("创建核销员无需指定角色");
        }
        var created = checkers.create(principal, text(body, "requestId"), text(body, "username"),
                text(body, "password"), codes(body));
        return ResponseEntity.status(created.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore()).body(created);
    }

    @PutMapping("/{username}/attractions")
    public ResponseEntity<CheckerAccountService.Replaced> replaceGrants(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @PathVariable String username, @RequestBody JsonNode body) {
        AccountService.Principal principal = accounts.require(header, Role.ADMIN);
        String reason = body.has("reason") ? text(body, "reason") : null;
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(checkers.replaceGrants(principal, username, text(body, "requestId"), codes(body), reason));
    }

    @GetMapping
    public ResponseEntity<CheckersResponse> list(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header) {
        accounts.require(header, Role.ADMIN);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new CheckersResponse(checkers.list()));
    }

    private static List<String> codes(JsonNode body) {
        JsonNode value = body.path("attractionCodes");
        if (!value.isArray()) {
            throw TicketingException.invalid("授权景点列表必须为数组");
        }
        List<String> codes = new ArrayList<>();
        for (JsonNode code : value) {
            if (!code.isTextual()) {
                throw TicketingException.invalid("授权景点编号必须为字符串");
            }
            codes.add(code.textValue());
        }
        return codes;
    }

    public record CheckersResponse(List<CheckerAccountService.CheckerView> checkers) { }
}
