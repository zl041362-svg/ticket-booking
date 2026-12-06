package cn.edu.sunshine.ticketbooking.catalog;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class AttractionCatalog {
    private static final String CATALOG_SELECT = """
            SELECT a.code, a.name, a.region, a.opening_hours, a.description, a.notice, a.refund_rule,
                   s.code AS session_code, s.starts_at, s.ends_at, s.sales_cutoff_at,
                   s.capacity, s.available_count, s.reserved_count, s.sold_count
            FROM attractions a
            LEFT JOIN visit_sessions s ON s.attraction_id = a.id
            """;
    private static final String SORT_ORDER = " ORDER BY a.code, s.starts_at, s.code";

    private final JdbcClient jdbc;

    AttractionCatalog(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    List<Attraction> search(String keyword) {
        String query = keyword.strip();
        if (query.codePointCount(0, query.length()) > 120) {
            throw TicketingException.invalid("搜索关键词不能超过 120 个字符");
        }
        return read(jdbc.sql(CATALOG_SELECT + """
                WHERE :keyword = '' OR LOCATE(:keyword, a.name) > 0 OR LOCATE(:keyword, a.region) > 0
                """ + SORT_ORDER).param("keyword", query));
    }

    public Attraction get(String code) {
        if (!VisitSessionCode.isValid(code)) {
            throw TicketingException.invalid("景点编号格式无效");
        }
        return read(jdbc.sql(CATALOG_SELECT + "WHERE a.code = :code" + SORT_ORDER).param("code", code))
                .stream().findFirst().orElseThrow(() -> TicketingException.notFound("景点不存在"));
    }

    public List<Attraction> forChecker(long accountId) {
        return read(jdbc.sql(CATALOG_SELECT + """
                WHERE EXISTS (
                    SELECT 1 FROM attraction_checker_grants g
                    WHERE g.attraction_id = a.id AND g.account_id = :accountId
                )
                """ + SORT_ORDER).param("accountId", accountId));
    }

    public Long findId(String code) {
        if (!VisitSessionCode.isValid(code)) {
            throw TicketingException.invalid("景点编号格式无效");
        }
        return jdbc.sql("SELECT id FROM attractions WHERE code = :code")
                .param("code", code)
                .query(Long.class)
                .optional()
                .orElse(null);
    }

    private static List<Attraction> read(JdbcClient.StatementSpec statement) {
        return statement.query(rows -> {
            Map<String, Attraction> matches = new LinkedHashMap<>();
            while (rows.next()) {
                String code = rows.getString("code");
                Attraction attraction = matches.get(code);
                if (attraction == null) {
                    attraction = new Attraction(code, rows.getString("name"), rows.getString("region"),
                            rows.getString("opening_hours"), rows.getString("description"),
                            rows.getString("notice"), rows.getString("refund_rule"), new ArrayList<>());
                    matches.put(code, attraction);
                }
                String sessionCode = rows.getString("session_code");
                if (sessionCode != null) {
                    attraction.sessions().add(readSession(rows, sessionCode));
                }
            }
            return List.copyOf(matches.values());
        });
    }

    private static Session readSession(ResultSet row, String code) throws SQLException {
        return new Session(code, VisitSessionReader.readTicketingTime(row, "starts_at"),
                VisitSessionReader.readTicketingTime(row, "ends_at"), VisitSessionReader.readTicketingTime(row, "sales_cutoff_at"),
                VisitSessionReader.readQuota(row));
    }

    public record Attraction(String code, String name, String region, String openingHours, String description,
                             String notice, String refundRule, List<Session> sessions) { }

    public record Session(String sessionCode, OffsetDateTime startsAt, OffsetDateTime endsAt,
                          OffsetDateTime salesCutoffAt, VisitSession.Quota quota) { }
}
