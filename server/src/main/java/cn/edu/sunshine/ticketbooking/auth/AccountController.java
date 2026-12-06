package cn.edu.sunshine.ticketbooking.auth;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import cn.edu.sunshine.ticketbooking.auth.AccountService.Role;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import static cn.edu.sunshine.ticketbooking.api.TicketingInput.text;

@RestController
@RequestMapping("/api/v1")
public class AccountController {
    private final AccountService accounts;

    AccountController(AccountService accounts) {
        this.accounts = accounts;
    }

    @PostMapping("/auth/register")
    public ResponseEntity<AccountService.Registered> register(@RequestBody JsonNode input) {
        if (input.has("role")) {
            throw TicketingException.invalid("游客注册无需指定角色");
        }
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
                .body(accounts.register(text(input, "username"), text(input, "password")));
    }

    @PostMapping("/auth/login")
    public ResponseEntity<AccountService.Login> login(@RequestBody JsonNode input) {
        return login(input, Role.TOURIST);
    }

    @PostMapping("/admin/auth/login")
    public ResponseEntity<AccountService.Login> adminLogin(@RequestBody JsonNode input) {
        return login(input, Role.ADMIN);
    }

    @PostMapping("/auth/logout")
    public ResponseEntity<Void> logout(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header) {
        accounts.logout(header);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    private ResponseEntity<AccountService.Login> login(JsonNode input, Role role) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(accounts.login(text(input, "username"), text(input, "password"), role));
    }
}
