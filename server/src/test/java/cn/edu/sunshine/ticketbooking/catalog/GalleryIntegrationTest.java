package cn.edu.sunshine.ticketbooking.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doThrow;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:mysql://127.0.0.1:3306/ticket_booking_test",
        "ticketing.close.scan-enabled=false",
        "TICKET_ADMIN_USERNAME=m21_it_admin",
        "TICKET_ADMIN_PASSWORD=Integration-only-M21-Admin-42"
})
@AutoConfigureMockMvc
@ActiveProfiles("local")
@EnabledIfEnvironmentVariable(named = "TICKET_BOOKING_VERIFY_DB", matches = "true")
@Transactional
class GalleryIntegrationTest {
    private static final String SITE = "QA-GALLERY-A";
    private static final String OTHER = "QA-GALLERY-B";
    private static final String ADMIN = "/api/v1/admin/attractions/";
    private static final String GALLERY = ADMIN + SITE + "/gallery";
    private static final String MEDIA = "/api/v1/media/";
    private static final String PASSWORD = "Integration-only-M21-Admin-42";
    // Self-generated 16 x 10 green VP8 image. The Java runtime needs a decoder only.
    private static final byte[] WEBP = Base64.getDecoder().decode(
            "UklGRjwAAABXRUJQVlA4IDAAAAAQAgCdASoQAAoAAQAcJaACdLoB+AH4AAPIAP72E1/+mijCmPsAf/Z3NqpD+3cAAAA=");
    private static final Path ROOT = Path.of("..", "草稿", "M5.2", "gallery-it-" + UUID.randomUUID())
            .toAbsolutePath().normalize();

    @DynamicPropertySource
    static void isolatedMedia(DynamicPropertyRegistry registry) {
        registry.add("ticketing.media.root", ROOT::toString);
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired ObjectMapper json;
    @MockitoSpyBean GalleryStorage storage;
    private String admin;

    @BeforeEach
    void fixtures() throws Exception {
        jdbc.sql("INSERT INTO attractions(code,name) VALUES (?, '测试相册甲'), (?, '测试相册乙')")
                .params(SITE, OTHER).update();
        admin = login("/admin/auth/login", "m21_it_admin");
    }

    private String login(String endpoint, String username) throws Exception {
        var result = mvc.perform(post("/api/v1" + endpoint).contentType(APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", username, "password", PASSWORD))))
                .andExpect(status().isOk());
        return "Bearer " + read(result).path("token").asText();
    }

    private JsonNode read(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsByteArray());
    }

    private byte[] picture(String format, int width, int height) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new MemoryCacheImageOutputStream(bytes)) {
            assertThat(ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), format, out)).isTrue();
        }
        return bytes.toByteArray();
    }

    private ResultActions upload(String token, String code, byte[] bytes, String mime, String usage) throws Exception {
        var file = new MockMultipartFile("file", "sample." + mime.substring(6), mime, bytes);
        return mvc.perform(multipart(ADMIN + code + "/images").file(file).header("Authorization", token)
                .param("alt", "测试风景").param("source", "自制测试图")
                .param("license", "仅用于测试").param("usage", usage));
    }

    private String draft(String code, byte[] bytes, String mime) throws Exception {
        var result = upload(admin, code, bytes, mime, "DEMO").andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("DRAFT")).andExpect(jsonPath("$.usage").value("DEMO"))
                .andExpect(jsonPath("$.source").value("自制测试图")).andExpect(jsonPath("$.license").value("仅用于测试"));
        var image = read(result);
        String id = image.path("id").asText();
        assertThat(image.path("url").asText()).isEqualTo(MEDIA + id);
        assertThat(image.path("thumbnailUrl").asText()).isEqualTo(MEDIA + id + "?size=thumb");
        return id;
    }

    private ResultActions save(String token, String request, int version, String cover, String... ids) throws Exception {
        var body = json.createObjectNode().put("requestId", request).put("version", version).put("coverId", cover);
        var items = body.putArray("images");
        for (int i = 0; i < ids.length; i++) items.addObject().put("id", ids[i]).put("alt", "展图" + (i + 1));
        return mvc.perform(put(GALLERY).header("Authorization", token).contentType(APPLICATION_JSON)
                .content(json.writeValueAsBytes(body)));
    }

    private ResultActions gallery() throws Exception {
        return mvc.perform(get(GALLERY).header("Authorization", admin)).andExpect(status().isOk());
    }

    @Test
    void decodesWebpAndScalesPngButKeepsDraftsPrivate() throws Exception {
        String webp = draft(SITE, WEBP, "image/webp");
        String png = draft(SITE, picture("png", 960, 640), "image/png");
        gallery().andExpect(jsonPath("$.version").value(0)).andExpect(jsonPath("$.images.length()").value(2));
        mvc.perform(get(MEDIA + webp)).andExpect(status().isNotFound());
        mvc.perform(get(MEDIA + png).param("size", "thumb")).andExpect(status().isNotFound());
        mvc.perform(get(MEDIA + webp).header("Authorization", admin)).andExpect(status().isOk())
                .andExpect(content().contentType("image/webp")).andExpect(content().bytes(WEBP));
        var thumb = mvc.perform(get(MEDIA + png).param("size", "thumb").header("Authorization", admin))
                .andExpect(status().isOk()).andExpect(content().contentType("image/png"))
                .andReturn().getResponse().getContentAsByteArray();
        var image = ImageIO.read(new MemoryCacheImageInputStream(new ByteArrayInputStream(thumb)));
        assertThat(image.getWidth()).isEqualTo(480);
        assertThat(image.getHeight()).isEqualTo(320);
    }

    @Test
    void replaysPublicationRejectsStaleAdminAndKeepsWithdrawalReversible() throws Exception {
        jdbc.sql("""
                INSERT INTO accounts(username,password_hash,role)
                SELECT 'gallery_other',password_hash,'ADMIN' FROM accounts WHERE username='m21_it_admin'
                """).update();
        String second = login("/admin/auth/login", "gallery_other");
        String a = draft(SITE, picture("jpeg", 40, 24), "image/jpeg");
        String b = draft(SITE, WEBP, "image/webp");
        var first = save(admin, "gallery-first", 0, b, a, b).andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1)).andExpect(jsonPath("$.coverId").value(b));
        assertThat(read(save(admin, "gallery-first", 0, b, a, b).andExpect(status().isOk()))).isEqualTo(read(first));
        save(admin, "gallery-first", 0, a, b, a).andExpect(status().isConflict());
        save(second, "gallery-stale", 0, a, a).andExpect(status().isConflict());
        gallery().andExpect(jsonPath("$.version").value(1)).andExpect(jsonPath("$.coverId").value(b))
                .andExpect(jsonPath("$.images[0].id").value(a));
        mvc.perform(get(MEDIA + b)).andExpect(status().isOk()).andExpect(content().bytes(WEBP));
        save(second, "gallery-sort", 1, a, b, a).andExpect(status().isOk())
                .andExpect(jsonPath("$.images[0].id").value(b)).andExpect(jsonPath("$.images[0].alt").value("展图1"))
                .andExpect(jsonPath("$.coverId").value(a));
        save(admin, "gallery-remove", 2, null, b).andExpect(status().isOk())
                .andExpect(jsonPath("$.coverId").value(b)).andExpect(jsonPath("$.images[1].status").value("WITHDRAWN"));
        mvc.perform(get(MEDIA + a)).andExpect(status().isNotFound());
        save(admin, "gallery-empty", 3, null).andExpect(status().isOk()).andExpect(jsonPath("$.coverId").value(nullValue()));
        mvc.perform(get(MEDIA + b).param("size", "thumb")).andExpect(status().isNotFound());
        save(admin, "gallery-restore", 4, null, a).andExpect(status().isOk())
                .andExpect(jsonPath("$.coverId").value(a)).andExpect(jsonPath("$.version").value(5));
        mvc.perform(get(MEDIA + a)).andExpect(status().isOk()).andExpect(content().contentType("image/jpeg"));
    }

    @Test
    void deniesNonAdminsOnAllWritesAndDoesNotLeakDrafts() throws Exception {
        jdbc.sql("""
                INSERT INTO accounts(username,password_hash,role)
                SELECT 'gallery_visitor',password_hash,'TOURIST' FROM accounts WHERE username='m21_it_admin'
                """).update();
        String tourist = login("/auth/login", "gallery_visitor");
        mvc.perform(get(GALLERY)).andExpect(status().isUnauthorized());
        mvc.perform(get(GALLERY).header("Authorization", tourist)).andExpect(status().isForbidden());
        upload(tourist, SITE, WEBP, "image/webp", "PUBLIC").andExpect(status().isForbidden());
        var image = read(upload(admin, SITE, WEBP, "image/webp", "PUBLIC").andExpect(status().isCreated())
                .andExpect(jsonPath("$.usage").value("PUBLIC")));
        var id = image.path("id").asText();
        save(tourist, "gallery-tourist", 0, id, id).andExpect(status().isForbidden());
        mvc.perform(get(MEDIA + id).header("Authorization", tourist)).andExpect(status().isNotFound());
        detail().andExpect(jsonPath("$.images.length()").value(0)).andExpect(jsonPath("$.coverUrl").value(nullValue()));
    }

    @Test
    void rejectsFakeCorruptOversizedOrUnsupportedFilesBeforeCreatingAnyRecord() throws Exception {
        upload(admin, SITE, "<html>".getBytes(), "image/jpeg", "DEMO").andExpect(status().isBadRequest());
        upload(admin, SITE, picture("gif", 20, 20), "image/png", "DEMO").andExpect(status().isBadRequest());
        upload(admin, SITE, java.util.Arrays.copyOf(WEBP, 18), "image/webp", "DEMO").andExpect(status().isBadRequest());
        upload(admin, SITE, new byte[5 * 1024 * 1024 + 1], "image/png", "DEMO")
                .andExpect(status().is(413)).andExpect(jsonPath("$.code").value("IMAGE_TOO_LARGE"));
        upload(admin, SITE, picture("png", 8193, 1), "image/png", "DEMO").andExpect(status().isBadRequest());
        upload(admin, SITE, WEBP, "image/webp", "UNKNOWN").andExpect(status().isBadRequest());
        assertThat(jdbc.sql("""
                SELECT COUNT(*) FROM attraction_images i JOIN attractions a ON a.id=i.attraction_id WHERE a.code=?
                """).param(SITE).query(Integer.class).single()).isZero();
    }

    @Test
    void rejectsForeignDuplicateAndNinthImagesAndInvalidCoverWithoutChangingPublication() throws Exception {
        String[] ids = new String[9];
        for (int i = 0; i < ids.length; i++) ids[i] = draft(SITE, WEBP, "image/webp");
        String foreign = draft(OTHER, WEBP, "image/webp");
        save(admin, "gallery-eight", 0, ids[1], java.util.Arrays.copyOf(ids, 8)).andExpect(status().isOk());
        save(admin, "gallery-nine", 1, ids[0], ids).andExpect(status().isBadRequest());
        save(admin, "gallery-foreign", 1, foreign, foreign).andExpect(status().isBadRequest());
        save(admin, "gallery-duplicate", 1, null, ids[0], ids[0]).andExpect(status().isBadRequest());
        save(admin, "gallery-bad-cover", 1, ids[1], ids[0]).andExpect(status().isBadRequest());
        gallery().andExpect(jsonPath("$.version").value(1)).andExpect(jsonPath("$.coverId").value(ids[1]));
        detail().andExpect(jsonPath("$.images.length()").value(8))
                .andExpect(jsonPath("$.images[0].id").value(ids[0]))
                .andExpect(jsonPath("$.images[7].id").value(ids[7]))
                .andExpect(jsonPath("$.images[0].source").doesNotExist())
                .andExpect(jsonPath("$.images[0].license").doesNotExist())
                .andExpect(jsonPath("$.coverUrl").value(MEDIA + ids[1] + "?size=thumb"));
    }

    @Test
    void interruptedThumbnailWriteLeavesOnlyAQuarantinedRecordAndUnchangedGallery() throws Exception {
        String active = draft(SITE, WEBP, "image/webp");
        save(admin, "gallery-base", 0, active, active).andExpect(status().isOk());
        doThrow(new IOException("simulated interruption")).when(storage).write(startsWith("thumb/"), any(byte[].class));
        upload(admin, SITE, WEBP, "image/webp", "PUBLIC").andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("MEDIA_WRITE_FAILED"));
        String failed = jdbc.sql("""
                SELECT i.id FROM attraction_images i JOIN attractions a ON a.id=i.attraction_id
                WHERE a.code=? AND i.status='FAILED'
                """).param(SITE).query(String.class).single();
        assertThat(Files.readAllBytes(ROOT.resolve("original").resolve(failed))).isEqualTo(WEBP);
        assertThat(ROOT.resolve("thumb").resolve(failed)).doesNotExist();
        mvc.perform(get(MEDIA + failed).header("Authorization", admin)).andExpect(status().isNotFound());
        save(admin, "gallery-failed", 1, failed, failed).andExpect(status().isBadRequest());
        gallery().andExpect(jsonPath("$.version").value(1)).andExpect(jsonPath("$.images.length()").value(1))
                .andExpect(jsonPath("$.coverId").value(active));
        mvc.perform(get(MEDIA + active)).andExpect(status().isOk()).andExpect(content().bytes(WEBP));
    }

    private ResultActions detail() throws Exception {
        return mvc.perform(get("/api/v1/attractions/" + SITE)).andExpect(status().isOk());
    }
}
