package cn.edu.sunshine.ticketbooking.order;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import java.time.*;
import java.util.*;
import java.security.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import static java.nio.charset.StandardCharsets.UTF_8;

@Repository
class TouristOrders {
    private final JdbcClient jdbc;
    // Only a page continuation, never a credential. Restart invalidates outstanding cursors.
    private final byte[] key = new byte[32];
    TouristOrders(JdbcClient jdbc) {
        this.jdbc = jdbc;
        new SecureRandom().nextBytes(key);
    }

    record Summary(String orderNo, String status, String attractionName, String sessionCode,
                   String ticketTypeName, OffsetDateTime startsAt, OffsetDateTime createdAt,
                   int quantity, int usedCount, long totalPriceFen) {}
    record Page(List<Summary> items, String nextCursor) {}

    Page list(long account, Map<String,String> params) {
        if (!Set.of("statusGroup","limit","cursor").containsAll(params.keySet()))
            throw TicketingException.invalid("仅支持订单状态、游标与页大小");
        String group = params.getOrDefault("statusGroup","ALL");
        String filter = switch (group) {
            case "ALL" -> "";
            case "REFUND_PROCESSING" -> " AND status IN ('REFUND_REVIEWING','REFUNDING')";
            case "PENDING_PAYMENT","PAID","CLOSED","REFUNDED" -> " AND status = :status";
            default -> throw TicketingException.invalid("无效的订单筛选条件");
        };
        String size = params.getOrDefault("limit","20");
        if (!size.matches("[1-9][0-9]?|100")) throw TicketingException.invalid("每页限 1 至 100 条");
        int limit = Integer.parseInt(size);
        String cursor = params.get("cursor");
        String boundary = cursor == null ? "" :
                " AND (created_at_utc < :time OR (created_at_utc = :time AND id < :id))";
        // Materialize the bounded page before counting tickets. A multi-ticket order stays one row.
        var query = jdbc.sql("""
                SELECT p.*, (SELECT COUNT(*) FROM electronic_tickets t
                             WHERE t.order_id=p.id AND t.status='USED') AS used_count
                FROM (SELECT id,order_no,status,attraction_name,session_code,ticket_type_name,
                             starts_at,created_at_utc,quantity,total_price_fen
                      FROM ticket_orders WHERE account_id=:account
                """ + filter + boundary + """
                      ORDER BY created_at_utc DESC,id DESC LIMIT :size) p
                ORDER BY p.created_at_utc DESC,p.id DESC
                """).param("account",account).param("size",limit+1);
        if (filter.contains(":status")) query = query.param("status",group);
        if (cursor != null) {
            try {
                if (cursor.length() > 160) throw new IllegalArgumentException();
                String[] parts = cursor.split("[.]",-1);
                if (parts.length != 2 || !MessageDigest.isEqual(sign(account,group,parts[0]).getBytes(UTF_8),
                        cursor.getBytes(UTF_8))) throw new IllegalArgumentException();
                String[] values = new String(Base64.getUrlDecoder().decode(parts[0]),UTF_8).split(",");
                query = query.param("time",LocalDateTime.parse(values[0])).param("id",Long.parseLong(values[1]));
            } catch (IllegalArgumentException ex) {
                throw TicketingException.invalid("游标无效，请刷新第一页");
            }
        }
        record Row(long id, LocalDateTime time, Summary summary) {}
        var rows = query.query((r,i) -> {
            var time = r.getObject("created_at_utc",LocalDateTime.class);
            var zone = TicketOrderRepository.TICKETING_ZONE;
            return new Row(r.getLong("id"),time,new Summary(r.getString("order_no"),r.getString("status"),
                    r.getString("attraction_name"),r.getString("session_code"),r.getString("ticket_type_name"),
                    r.getObject("starts_at",LocalDateTime.class).atZone(zone).toOffsetDateTime(),
                    time.atOffset(ZoneOffset.UTC).atZoneSameInstant(zone).toOffsetDateTime(),
                    r.getInt("quantity"),r.getInt("used_count"),r.getLong("total_price_fen")));
        }).list();
        String next = null;
        if (rows.size() > limit) {
            var last = rows.get(limit-1);
            next = sign(account,group,encode((last.time()+","+last.id()).getBytes(UTF_8)));
        }
        return new Page(rows.stream().limit(limit).map(Row::summary).toList(),next);
    }

    private static String encode(byte[] value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    private String sign(long account,String group,String data) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key,"HmacSHA256"));
            return data+"."+encode(mac.doFinal((account+":"+group+":"+data).getBytes(UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
