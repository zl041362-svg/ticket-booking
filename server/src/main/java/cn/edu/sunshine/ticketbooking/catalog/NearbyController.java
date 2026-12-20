package cn.edu.sunshine.ticketbooking.catalog;

import cn.edu.sunshine.ticketbooking.auth.AccountService;
import cn.edu.sunshine.ticketbooking.auth.AccountService.Role;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
public class NearbyController {
    private final ReferencePoints points;
    private final NearbyPlaces nearby;
    private final AccountService accounts;

    NearbyController(ReferencePoints points, NearbyPlaces nearby, AccountService accounts) {
        this.points = points;
        this.nearby = nearby;
        this.accounts = accounts;
    }

    @GetMapping("/attractions/{code}/nearby")
    public ResponseEntity<NearbyPlaces.Result> nearby(@PathVariable String code,
            @RequestParam(defaultValue = "DINING") String category,
            @RequestParam(defaultValue = "3000") String radius,
            @RequestParam(defaultValue = "RECOMMENDED") String sort,
            @RequestParam(defaultValue = "1") String page) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(nearby.search(code, NearbyPlaces.Query.parse(category, radius, sort, page)));
    }

    @GetMapping("/admin/attractions/{code}/reference-point")
    public ResponseEntity<ReferencePoints.Point> reference(@PathVariable String code,
            @RequestHeader(value = "Authorization", required = false) String auth) {
        accounts.require(auth, Role.ADMIN);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(points.read(code));
    }

    @PutMapping("/admin/attractions/{code}/reference-point")
    public ResponseEntity<ReferencePoints.Point> update(@PathVariable String code,
            @RequestHeader(value = "Authorization", required = false) String auth, @RequestBody JsonNode body) {
        var admin = accounts.require(auth, Role.ADMIN);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(points.update(code, admin.id(), body));
    }
}
