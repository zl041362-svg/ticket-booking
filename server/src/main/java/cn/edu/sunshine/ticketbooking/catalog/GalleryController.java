package cn.edu.sunshine.ticketbooking.catalog;

import cn.edu.sunshine.ticketbooking.auth.AccountService;
import cn.edu.sunshine.ticketbooking.auth.AccountService.Role;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1")
public class GalleryController {
    private final GalleryService service;
    private final AccountService accounts;

    GalleryController(GalleryService service, AccountService accounts) {
        this.service = service;
        this.accounts = accounts;
    }

    @GetMapping("/admin/attractions/{code}/gallery")
    public ResponseEntity<GalleryService.Gallery> gallery(@PathVariable String code,
            @RequestHeader(value = "Authorization", required = false) String auth) {
        accounts.require(auth, Role.ADMIN);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.get(code));
    }

    @PostMapping(value = "/admin/attractions/{code}/images", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public GalleryService.Managed upload(@PathVariable String code,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestParam(required = false) MultipartFile file, @RequestParam String alt,
            @RequestParam String source, @RequestParam String license, @RequestParam String usage) {
        return service.upload(accounts.require(auth, Role.ADMIN).id(), code, file, alt, source, license, usage);
    }

    @PutMapping("/admin/attractions/{code}/gallery")
    public GalleryService.Gallery publish(@PathVariable String code,
            @RequestHeader(value = "Authorization", required = false) String auth, @RequestBody JsonNode input) {
        return service.publish(accounts.require(auth, Role.ADMIN).id(), code, input);
    }

    @GetMapping("/media/{id}")
    public ResponseEntity<byte[]> media(@PathVariable String id, @RequestParam(defaultValue = "") String size,
            @RequestHeader(value = "Authorization", required = false) String auth) {
        var media = service.media(id, size, auth);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Content-Type-Options", "nosniff")
                .contentType(MediaType.parseMediaType(media.mime())).body(media.bytes());
    }
}
