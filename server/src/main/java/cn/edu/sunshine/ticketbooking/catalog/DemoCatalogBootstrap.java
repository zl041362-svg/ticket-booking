package cn.edu.sunshine.ticketbooking.catalog;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@Profile("demo")
@Order(100)
class DemoCatalogBootstrap implements ApplicationRunner {
    private static final String IMAGE_ID = "556b3872-a7d3-49ac-b451-9562e0845920";
    private final JdbcClient db;
    private final GalleryStorage storage;
    private final Environment environment;

    DemoCatalogBootstrap(JdbcClient db, GalleryStorage storage, Environment environment) {
        this.db = db;
        this.storage = storage;
        this.environment = environment;
    }

    @Override
    @Transactional(rollbackFor = IOException.class)
    public void run(ApplicationArguments args) throws IOException {
        var attraction = db.sql("SELECT id FROM attractions WHERE code='SUNSHINE'").query(Long.class).optional();
        var admin = db.sql("SELECT id FROM accounts WHERE username=? AND role='ADMIN'")
                .param(environment.getProperty("TICKET_ADMIN_USERNAME", "admin"))
                .query(Long.class).optional();
        if (attraction.isEmpty() || admin.isEmpty()) return;
        db.sql("""
                INSERT INTO attraction_reference_points
                    (attraction_id,longitude,latitude,coordinate_system,source_label,enabled,version,updated_by,updated_at_utc)
                SELECT ?,119.447887,26.005046,'GCJ-02','高德地点搜索：阳光学院（福州校本部）',TRUE,1,?,UTC_TIMESTAMP(6)
                WHERE NOT EXISTS (SELECT 1 FROM attraction_reference_points WHERE attraction_id=?)
                """).param(attraction.get()).param(admin.get()).param(attraction.get()).update();
        if (db.sql("SELECT 1 FROM attraction_images WHERE id=?").param(IMAGE_ID).query(Integer.class).optional().isPresent()) return;
        seedImage("original/" + IMAGE_ID, "demo-media/sunshine.jpg");
        seedImage("thumb/" + IMAGE_ID, "demo-media/sunshine-thumb.png");
        db.sql("""
                INSERT INTO attraction_images
                    (id,attraction_id,alt,source_label,license_label,usage_kind,status,sort_order,
                     original_key,thumbnail_key,mime,width_px,height_px,byte_size,uploaded_by,created_at_utc)
                VALUES (?,?,'刚健笃实，辉光日新','1','1','DEMO','PUBLISHED',1,?,?,'image/jpeg',1024,768,115500,?,UTC_TIMESTAMP(6))
                """).param(IMAGE_ID).param(attraction.get()).param("original/" + IMAGE_ID)
                .param("thumb/" + IMAGE_ID).param(admin.get()).update();
    }

    private void seedImage(String key, String resource) throws IOException {
        try (var input = new ClassPathResource(resource).getInputStream()) {
            try {
                storage.write(key, input.readAllBytes());
            } catch (FileAlreadyExistsException ignored) {
                // The same demo image may already exist in the local media directory.
            }
        }
    }
}
