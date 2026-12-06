package cn.edu.sunshine.ticketbooking.auth;

import java.time.OffsetDateTime;
import java.util.List;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import cn.edu.sunshine.ticketbooking.auth.AccountService.Role;
import cn.edu.sunshine.ticketbooking.catalog.AttractionCatalog;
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
@RequestMapping("/api/v1")
public class CheckerController {
    private final AccountService accounts;
    private final CheckerAccountService checkers;
    private final AttractionCatalog catalog;

    CheckerController(AccountService accounts, CheckerAccountService checkers, AttractionCatalog catalog) {
        this.accounts = accounts;
        this.checkers = checkers;
        this.catalog = catalog;
    }

    @PostMapping("/checker/auth/login")
    public ResponseEntity<LoginResponse> login(@RequestBody JsonNode input) {
        AccountService.Login login = accounts.login(text(input, "username"), text(input, "password"), Role.CHECKER);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new LoginResponse(login.username(), login.role().name(), login.token(), login.expiresAt(),
                        checkers.codesForUsername(login.username())));
    }

    @GetMapping("/checker/attractions")
    public ResponseEntity<AttractionsResponse> attractions(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header) {
        AccountService.Principal principal = accounts.require(header, Role.CHECKER);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new AttractionsResponse(principal.username(), catalog.forChecker(principal.id())));
    }

    @GetMapping("/checker/attractions/{attractionCode}")
    public ResponseEntity<AttractionCatalog.Attraction> attraction(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
            @PathVariable String attractionCode) {
        AccountService.Principal principal = accounts.require(header, Role.CHECKER);
        Long attractionId = catalog.findId(attractionCode);
        if (attractionId == null) {
            throw TicketingException.notFound("景点不存在");
        }
        if (!checkers.hasGrant(principal.id(), attractionId)) {
            throw new TicketingException(HttpStatus.FORBIDDEN, "ATTRACTION_NOT_AUTHORIZED", "未获该景点授权");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(catalog.get(attractionCode));
    }

    public record LoginResponse(String username, String role, String token, OffsetDateTime expiresAt,
                                List<String> authorizedAttractionCodes) { }

    public record AttractionsResponse(String username, List<AttractionCatalog.Attraction> attractions) { }
}
