package cn.edu.sunshine.ticketbooking.catalog;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import cn.edu.sunshine.ticketbooking.auth.AccountService;
import cn.edu.sunshine.ticketbooking.auth.AccountService.Role;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/admin/closures")
public class ClosureController {
    private final AccountService accounts;
    private final ClosureService closures;
    private final ObjectMapper strict;

    ClosureController(AccountService accounts, ClosureService closures, ObjectMapper json) {
        this.accounts=accounts;
        this.closures=closures;
        strict=json.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
    }
    private <T> T body(JsonNode value,Class<T> type) {
        if(value==null||!value.isObject()) throw TicketingException.invalid("请输入公告参数");
        try { return strict.treeToValue(value,type); }
        catch(com.fasterxml.jackson.core.JsonProcessingException error) {
            throw TicketingException.invalid("公告参数格式无效，请检查时间、版本及字段");
        }
    }
    private static long id(String raw) {
        try { long id=Long.parseLong(raw); if(id>0&&Long.toString(id).equals(raw)) return id; }
        catch(NumberFormatException ignored) { }
        throw TicketingException.invalid("公告编号无效");
    }
    @ModelAttribute
    void noStore(HttpServletResponse response) { response.setHeader("Cache-Control","no-store"); }

    @GetMapping
    public List<ClosureService.Announcement> list(@RequestHeader(value="Authorization",required=false) String header,
                                                  @RequestParam String attractionCode) {
        accounts.require(header,Role.ADMIN);
        return closures.list(attractionCode);
    }
    @PostMapping("/preview")
    public ClosureService.Preview preview(@RequestHeader(value="Authorization",required=false) String header,@RequestBody JsonNode value) {
        accounts.require(header,Role.ADMIN);
        return closures.preview(body(value,ClosureService.Input.class));
    }
    @PostMapping
    public ClosureService.Published publish(@RequestHeader(value="Authorization",required=false) String header,@RequestBody JsonNode value) {
        var admin=accounts.require(header,Role.ADMIN);
        return closures.publish(admin,body(value,ClosureService.Publish.class));
    }
    @PostMapping("/{id}/reopen")
    public ClosureService.Reopened reopen(@RequestHeader(value="Authorization",required=false) String header,@PathVariable String id,@RequestBody JsonNode value) {
        var admin=accounts.require(header,Role.ADMIN);
        return closures.reopen(admin,id(id),body(value,ClosureService.Reopen.class));
    }
    @GetMapping("/{id}/orders")
    public ClosureService.FollowupPage orders(@RequestHeader(value="Authorization",required=false) String header,@PathVariable String id,
                                              @RequestParam(defaultValue="ALL") String state,@RequestParam(required=false) String cursor,
                                              @RequestParam(defaultValue="20") int limit) {
        var admin=accounts.require(header,Role.ADMIN);
        return closures.orders(admin.id(),id(id),state,cursor,limit);
    }
    @PutMapping("/{id}/orders/{orderNo}/handling")
    public ClosureService.Followup handle(@RequestHeader(value="Authorization",required=false) String header,@PathVariable String id,
                                          @PathVariable String orderNo,@RequestBody JsonNode value) {
        var admin=accounts.require(header,Role.ADMIN);
        return closures.handle(admin,id(id),orderNo,body(value,ClosureService.Handling.class));
    }
}
