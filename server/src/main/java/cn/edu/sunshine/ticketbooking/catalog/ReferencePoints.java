package cn.edu.sunshine.ticketbooking.catalog;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

@Service
class ReferencePoints {
    private final JdbcClient db;
    private final AttractionCatalog catalog;
    private final Clock clock;

    ReferencePoints(JdbcClient db, AttractionCatalog catalog, Clock clock) {
        this.db = db;
        this.catalog = catalog;
        this.clock = clock;
    }

    record Point(BigDecimal longitude, BigDecimal latitude, String coordinateSystem,
                 String source, boolean enabled, long version, String updatedAt) {
        static Point empty() { return new Point(null, null, null, null, false, 0, null); }
    }

    long site(String code) {
        Long id = catalog.findId(code);
        if (id == null) throw TicketingException.notFound("景点不存在");
        return id;
    }

    Point read(String code) {
        return readById(site(code));
    }

    private Point readById(long id) {
        return db.sql("""
                SELECT longitude,latitude,coordinate_system,source_label,enabled,version,updated_at_utc
                FROM attraction_reference_points WHERE attraction_id=?
                """).param(id).query((rs, i) -> new Point(rs.getBigDecimal(1), rs.getBigDecimal(2),
                rs.getString(3), rs.getString(4), rs.getBoolean(5), rs.getLong(6),
                rs.getObject(7, LocalDateTime.class).atOffset(ZoneOffset.UTC).toString()))
                .optional().orElseGet(Point::empty);
    }

    @Transactional
    public Point update(String code, long admin, JsonNode input) {
        if (input == null || !input.isObject() || !input.path("enabled").isBoolean()
                || !input.path("version").isIntegralNumber() || !input.path("version").canConvertToLong()
                || input.path("version").longValue() < 0) {
            throw TicketingException.invalid("参考点配置或版本无效");
        }
        long id = site(code);
        db.sql("SELECT id FROM attractions WHERE id=? FOR UPDATE").param(id).query(Long.class).single();
        Point old = readById(id);
        if (old.version() != input.path("version").longValue()) {
            throw TicketingException.conflict("REFERENCE_CHANGED", "参考点已变化，请重新读取");
        }
        boolean enabled = input.path("enabled").booleanValue();
        BigDecimal longitude, latitude;
        String source;
        if (enabled) {
            longitude = coordinate(input.path("longitude"), 180);
            latitude = coordinate(input.path("latitude"), 90);
            if (!"GCJ-02".equals(input.path("coordinateSystem").asText())) {
                throw TicketingException.invalid("请输入已确认的 GCJ-02 坐标");
            }
            if (!input.path("source").isTextual()) throw TicketingException.invalid("请填写参考点来源");
            source = input.path("source").asText().strip();
            if (source.isEmpty() || source.length() > 255) throw TicketingException.invalid("参考点来源须为 1–255 字");
        } else {
            if (old.version() == 0) return old;
            longitude = old.longitude();
            latitude = old.latitude();
            source = old.source();
        }
        var now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        db.sql("""
                INSERT INTO attraction_reference_points
                (attraction_id,longitude,latitude,coordinate_system,source_label,enabled,version,updated_by,updated_at_utc)
                VALUES (:id,:lon,:lat,'GCJ-02',:source,:enabled,:version,:admin,:now)
                ON DUPLICATE KEY UPDATE longitude=:lon,latitude=:lat,source_label=:source,
                    enabled=:enabled,version=:version,updated_by=:admin,updated_at_utc=:now
                """).param("id", id).param("lon", longitude).param("lat", latitude).param("source", source)
                .param("enabled", enabled).param("version", old.version() + 1).param("admin", admin)
                .param("now", now).update();
        return readById(id);
    }

    private static BigDecimal coordinate(JsonNode node, int maximum) {
        if (!node.isNumber()) throw TicketingException.invalid("经纬度必须为数字");
        BigDecimal value = node.decimalValue();
        if (value.scale() > 6 || value.abs().compareTo(BigDecimal.valueOf(maximum)) > 0) {
            throw TicketingException.invalid("经纬度超出范围或超过六位小数");
        }
        return value;
    }
}
