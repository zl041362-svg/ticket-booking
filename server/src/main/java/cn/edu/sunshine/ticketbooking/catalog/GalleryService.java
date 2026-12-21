package cn.edu.sunshine.ticketbooking.catalog;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import cn.edu.sunshine.ticketbooking.auth.AccountService;
import cn.edu.sunshine.ticketbooking.auth.AccountService.Role;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import static cn.edu.sunshine.ticketbooking.api.TicketingInput.text;

@Service
public class GalleryService {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final AttractionCatalog catalog;
    private final GalleryStorage storage;
    private final AccountService accounts;
    private final Clock clock;
    private final Restrictions restrictions;

    GalleryService(JdbcTemplate db, ObjectMapper json, AttractionCatalog catalog, GalleryStorage storage,
                   AccountService accounts, Clock clock, Restrictions restrictions) {
        this.db = db;
        this.json = json;
        this.catalog = catalog;
        this.storage = storage;
        this.accounts = accounts;
        this.clock = clock;
        this.restrictions = restrictions;
    }

    public record Image(String id, String alt, String url, String thumbnailUrl) {}
    public record Managed(String id, String alt, String url, String thumbnailUrl,
                          String source, String license, String usage, String status) {
        Managed(Image image, String source, String license, String usage, String status) {
            this(image.id(), image.alt(), image.url(), image.thumbnailUrl(), source, license, usage, status);
        }
    }
    public record Gallery(long version, String coverId, List<Managed> images) {}
    public record Detail(@JsonUnwrapped AttractionCatalog.Attraction attraction, String coverUrl, List<Image> images,
                         List<Restrictions.Interval> restrictions) {}
    record Media(String mime, byte[] bytes) {}

    private static Image image(String id, String alt) {
        String url = "/api/v1/media/" + id;
        return new Image(id, alt, url, url + "?size=thumb");
    }

    private long site(String code) {
        Long id = catalog.findId(code);
        if (id == null) throw TicketingException.notFound("景点不存在");
        return id;
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    public Map<String, String> covers() {
        Map<String, String> result = new HashMap<>();
        db.query("""
                SELECT a.code, i.id FROM attraction_galleries g JOIN attractions a ON a.id=g.attraction_id
                JOIN attraction_images i ON i.id=g.cover_id WHERE i.status='PUBLISHED'
                """, rs -> { result.put(rs.getString(1), image(rs.getString(2), "").thumbnailUrl()); });
        return result;
    }

    @Transactional(readOnly = true)
    public Detail detail(String code) {
        var attraction = catalog.get(code);
        var images = db.query("""
                SELECT i.id, i.alt FROM attraction_images i JOIN attractions a ON i.attraction_id=a.id
                WHERE a.code=? AND i.status='PUBLISHED' ORDER BY i.sort_order
                """, (rs, n) -> image(rs.getString(1), rs.getString(2)), code);
        return new Detail(attraction, covers().get(code), images,restrictions.forAttraction(code));
    }

    @Transactional(readOnly = true)
    public Gallery get(String code) {
        return gallery(site(code));
    }

    private Gallery gallery(long site) {
        var headers = db.query("SELECT version,cover_id FROM attraction_galleries WHERE attraction_id=?",
                (rs, n) -> new Gallery(rs.getLong(1), rs.getString(2), List.of()), site);
        var header = headers.isEmpty() ? new Gallery(0, null, List.of()) : headers.get(0);
        var items = db.query("""
                SELECT id,alt,source_label,license_label,usage_kind,status FROM attraction_images
                WHERE attraction_id=? AND status IN ('PUBLISHED','DRAFT','WITHDRAWN')
                ORDER BY sort_order IS NULL, sort_order, created_at_utc DESC,id
                """, (rs, n) -> new Managed(image(rs.getString(1), rs.getString(2)), rs.getString(3),
                rs.getString(4), rs.getString(5), rs.getString(6)), site);
        return new Gallery(header.version(), header.coverId(), items);
    }

    private static String label(String value, int max) {
        if (value == null || value.isBlank() || value.length() > max)
            throw TicketingException.invalid("请检查替代文字、来源和授权的长度及内容");
        return value.strip();
    }

    // Autocommit the WRITING row before touching disk. Interrupted writes never become visible.
    public Managed upload(long admin, String code, MultipartFile file, String alt, String source,
                          String license, String usage) {
        long site = site(code);
        alt = label(alt, 120);
        source = label(source, 255);
        license = label(license, 255);
        if (!"DEMO".equals(usage) && !"PUBLIC".equals(usage)) throw TicketingException.invalid("请选择授权范围");
        var picture = storage.prepare(file);
        String id = UUID.randomUUID().toString();
        String original = "original/" + id, thumb = "thumb/" + id;
        db.update("""
                INSERT INTO attraction_images(id,attraction_id,alt,source_label,license_label,usage_kind,status,
                original_key,thumbnail_key,mime,width_px,height_px,byte_size,uploaded_by,created_at_utc)
                VALUES (?,?,?,?,?,?,'WRITING',?,?,?,?,?,?,?,?)
                """, id, site, alt, source, license, usage, original, thumb, picture.mime(), picture.width(),
                picture.height(), picture.original().length, admin, now());
        try {
            storage.write(original, picture.original());
            storage.write(thumb, picture.thumb());
        } catch (IOException | SecurityException e) {
            db.update("UPDATE attraction_images SET status='FAILED' WHERE id=?", id);
            throw new TicketingException(HttpStatus.SERVICE_UNAVAILABLE, "MEDIA_WRITE_FAILED", "图片未保存，请联系管理员");
        }
        db.update("UPDATE attraction_images SET status='DRAFT' WHERE id=?", id);
        return new Managed(image(id, alt), source, license, usage, "DRAFT");
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Gallery publish(long admin, String code, JsonNode body) {
        String request = text(body, "requestId");
        if (!request.matches("[A-Za-z0-9._:-]{1,80}")) throw TicketingException.invalid("请求编号无效");
        long site = site(code);
        db.queryForObject("SELECT id FROM accounts WHERE id=? FOR UPDATE", Long.class, admin);
        var replay = db.query("""
                SELECT attraction_id,request_body,response_body FROM gallery_revisions WHERE admin_id=? AND request_id=?
                """, (rs, n) -> {
            try {
                if (site != rs.getLong(1) || !json.readTree(rs.getString(2)).equals(body))
                    throw TicketingException.conflict("REQUEST_CONFLICT", "请求编号已用于其他修改");
                return json.readValue(rs.getString(3), Gallery.class);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
        }, admin, request);
        if (!replay.isEmpty()) return replay.get(0);

        db.queryForObject("SELECT id FROM attractions WHERE id=? FOR UPDATE", Long.class, site);
        var current = gallery(site);
        var version = body.path("version");
        if (!version.isIntegralNumber() || !version.canConvertToLong() || !body.path("images").isArray()
                || body.get("images").size() > 8 || !body.has("coverId"))
            throw TicketingException.invalid("请提交相册版本、封面和最多 8 张图片");
        if (current.version() != version.longValue())
            throw TicketingException.conflict("GALLERY_VERSION_CONFLICT", "相册已更新，请刷新后重新确认");
        var valid = new HashSet<String>();
        current.images().forEach(item -> valid.add(item.id()));
        var ordered = new LinkedHashMap<String, String>();
        for (var entry : body.get("images")) {
            String id = text(entry, "id");
            if (!valid.remove(id)) throw TicketingException.invalid("图片重复或不属于本景点");
            ordered.put(id, label(text(entry, "alt"), 120));
        }
        String cover = body.get("coverId").isNull() ? ordered.keySet().stream().findFirst().orElse(null)
                : text(body, "coverId");
        if (cover != null && !ordered.containsKey(cover)) throw TicketingException.invalid("封面必须是展示中的图片");
        db.update("""
                UPDATE attraction_images SET sort_order=NULL,status='WITHDRAWN'
                WHERE attraction_id=? AND status='PUBLISHED'
                """, site);
        int position = 0;
        for (var entry : ordered.entrySet()) {
            db.update("UPDATE attraction_images SET alt=?,sort_order=?,status='PUBLISHED' WHERE id=? AND attraction_id=?",
                    entry.getValue(), ++position, entry.getKey(), site);
        }
        db.update("""
                INSERT INTO attraction_galleries(attraction_id,version,cover_id) VALUES (?,1,?)
                ON DUPLICATE KEY UPDATE version=version+1,cover_id=?
                """, site, cover, cover);
        Gallery result = gallery(site);
        try {
            db.update("""
                    INSERT INTO gallery_revisions(admin_id,request_id,attraction_id,version,request_body,response_body,published_at_utc)
                    VALUES (?,?,?,?,?,?,?)
                    """, admin, request, site, result.version(), body.toString(),
                    json.writeValueAsString(result), now());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        return result;
    }

    private record Resource(String status, String key, String mime) {}

    Media media(String id, String size, String header) {
        boolean thumb = "thumb".equals(size);
        if (!thumb && !size.isEmpty()) throw TicketingException.invalid("图片规格无效");
        var missing = TicketingException.notFound("图片不存在");
        if (!id.matches("[0-9a-f-]{36}")) throw missing;
        Resource resource = db.query("""
                SELECT status,original_key,thumbnail_key,mime FROM attraction_images
                WHERE id=? AND status IN ('PUBLISHED','DRAFT','WITHDRAWN')
                """, (rs, n) -> new Resource(rs.getString(1), rs.getString(thumb ? 3 : 2),
                thumb ? "image/png" : rs.getString(4)), id).stream().findFirst().orElseThrow(() -> missing);
        // Release the query connection before authenticating the admin or reading disk.
        if (!"PUBLISHED".equals(resource.status())) {
            if (header == null) throw missing;
            try { accounts.require(header, Role.ADMIN); }
            catch (TicketingException e) { throw missing; }
        }
        return new Media(resource.mime(), storage.read(resource.key()));
    }
}
