package cn.edu.sunshine.ticketbooking.message;

import cn.edu.sunshine.ticketbooking.auth.AccountService;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/me/messages")
public class VisitorMessageController {
    private final AccountService accounts;
    private final VisitorMessages messages;

    VisitorMessageController(AccountService accounts, VisitorMessages messages) {
        this.accounts=accounts;
        this.messages=messages;
    }
    private long owner(String token) { return accounts.require(token,AccountService.Role.TOURIST).id(); }

    @GetMapping
    public ResponseEntity<VisitorMessages.Page> list(
            @RequestHeader(value=HttpHeaders.AUTHORIZATION,required=false) String authorization,
            @RequestParam Map<String,String> params) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(messages.list(owner(authorization),params));
    }
    @GetMapping("/{id}")
    public ResponseEntity<VisitorMessages.Message> detail(
            @RequestHeader(value=HttpHeaders.AUTHORIZATION,required=false) String authorization,@PathVariable String id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(messages.detail(owner(authorization),id));
    }
    @PutMapping("/{id}/read")
    public ResponseEntity<VisitorMessages.Message> markRead(
            @RequestHeader(value=HttpHeaders.AUTHORIZATION,required=false) String authorization,@PathVariable String id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(messages.markRead(owner(authorization),id));
    }
}
