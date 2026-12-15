package cn.edu.sunshine.ticketbooking.catalog;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import cn.edu.sunshine.ticketbooking.catalog.TicketTypeCatalog.TicketType;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static cn.edu.sunshine.ticketbooking.catalog.VisitSessionReader.readTicketingTime;

@Service
@Transactional(readOnly = true)
public class TicketCalendar {
    private static final int LOOKAHEAD = 30;
    private final JdbcClient jdbc;
    private final Restrictions restrictions;
    private final GalleryService gallery;

    TicketCalendar(JdbcClient jdbc, Restrictions restrictions, GalleryService gallery) {
        this.jdbc = jdbc;
        this.restrictions = restrictions;
        this.gallery = gallery;
    }

    public record Search(LocalDate today, LocalDate date, List<Item> items) {}
    public record Item(String code, String name, String region, String coverUrl, long available,
                       Integer minPriceFen, String freeTicketName, String status, LocalDate nextAvailableDate) {}
    public record Month(LocalDate today, List<Day> days) {}
    public record Day(LocalDate date, String status, int availableSessionCount, long available,
                      Integer minPriceFen, String freeTicketName, LocalDate nextAvailableDate, List<Session> sessions) {}
    public record Session(String sessionCode, OffsetDateTime startsAt, OffsetDateTime endsAt,
                          OffsetDateTime salesCutoffAt, String status, int available, Integer minPriceFen,
                          String freeTicketName, List<TicketType> ticketTypes) {}

    public Search search(String keyword, String date, String availableOnly, String sort) {
        var now = restrictions.now();
        var today = now.toLocalDate();
        var selected = date == null ? today : parseDate(date);
        if (selected.isBefore(today)) throw TicketingException.invalid("游玩日期无效");
        String query = keyword.strip();
        if (query.codePointCount(0, query.length()) > 120)
            throw TicketingException.invalid("搜索关键词不能超过 120 个字符");
        if (!"true".equals(availableOnly) && !"false".equals(availableOnly))
            throw TicketingException.invalid("余票筛选条件无效");
        var order = ordering(sort);
        var sites = jdbc.sql("""
                SELECT id, code, name, region FROM attractions
                WHERE :keyword = '' OR LOCATE(:keyword, name) > 0 OR LOCATE(:keyword, region) > 0
                """).param("keyword", query).query(Site.class).list();
        if (sites.isEmpty()) return new Search(today, selected, List.of());
        var schedule = load(sites.stream().map(Site::id).toList(), selected, selected, now);
        var covers = gallery.covers();
        var items = new ArrayList<Item>();
        for (var site : sites) {
            var day = schedule.day(site.id(), selected);
            if ("true".equals(availableOnly) && day.available() == 0) continue;
            items.add(new Item(site.code(), site.name(), site.region(), covers.get(site.code()),
                    day.available(), day.minPriceFen(), day.freeTicketName(), day.status(), day.nextAvailableDate()));
        }
        items.sort(order);
        return new Search(today, selected, items);
    }

    private static Comparator<Item> ordering(String sort) {
        var code = Comparator.comparing(Item::code);
        if ("CODE_ASC".equals(sort)) return code;
        Comparator<Integer> price = switch (sort) {
            case "PRICE_ASC" -> Comparator.naturalOrder();
            case "PRICE_DESC" -> Comparator.reverseOrder();
            default -> throw TicketingException.invalid("排序方式无效");
        };
        return Comparator.comparing(Item::minPriceFen, Comparator.nullsLast(price)).thenComparing(code);
    }

    private static LocalDate parseDate(String value) {
        if (!value.matches("[1-9][0-9]{3}-[0-9]{2}-[0-9]{2}")) throw TicketingException.invalid("游玩日期无效");
        try {
            return LocalDate.parse(value);
        } catch (DateTimeException invalid) {
            throw TicketingException.invalid("游玩日期无效");
        }
    }

    public Month month(String code, String month) {
        if (!VisitSessionCode.isValid(code)) throw TicketingException.invalid("景点编号格式无效");
        YearMonth target;
        try {
            if (!month.matches("[1-9][0-9]{3}-[0-9]{2}")) throw TicketingException.invalid("游玩月份无效");
            target = YearMonth.parse(month);
        } catch (DateTimeException invalid) {
            throw TicketingException.invalid("游玩月份无效");
        }
        var now = restrictions.now();
        long id = jdbc.sql("SELECT id FROM attractions WHERE code = ?").param(code).query(Long.class)
                .optional().orElseThrow(() -> TicketingException.notFound("景点不存在"));
        var schedule = load(List.of(id), target.atDay(1), target.atEndOfMonth(), now);
        return new Month(now.toLocalDate(), target.atDay(1).datesUntil(target.plusMonths(1).atDay(1))
                .map(date -> schedule.day(id, date)).toList());
    }

    private record Site(long id, String code, String name, String region) {}
    private record Key(long site, LocalDate date) {}
    private record Slot(long site, String code, OffsetDateTime start, OffsetDateTime end, OffsetDateTime cutoff,
                        int quota, List<TicketType> types) {
        Session evaluate(OffsetDateTime now, List<Restrictions.Interval> intervals) {
            var applicable = intervals.stream().filter(i -> i.start().isBefore(end) && i.end().isAfter(start)).toList();
            var window = Restrictions.evaluate(now, applicable);
            String reason = window.bookReason(cutoff, quota, !types.isEmpty());
            if ("QUOTA_INSUFFICIENT".equals(reason)) reason = "SOLD_OUT";
            if (reason != null) return new Session(code, start, end, cutoff, reason, 0, null, null, types);
            var cheapest = types.stream().min(Comparator.comparingInt(TicketType::unitPriceFen)).orElseThrow();
            return new Session(code, start, end, cutoff, "AVAILABLE", quota, cheapest.unitPriceFen(),
                    cheapest.unitPriceFen() == 0 ? cheapest.name() : null, types);
        }
    }

    // A ticket type shares its session's stock. Collapse the join before summing any quantities.
    private Schedule load(List<Long> ids, LocalDate first, LocalDate last, OffsetDateTime now) {
        // MySQL DATETIME(6) ends at 9999-12-31 23:59:59.999999.
        var through = last.plusDays(LOOKAHEAD);
        if (through.getYear() > 9999) through = LocalDate.of(9999, 12, 31);
        var slots = jdbc.sql("""
                SELECT s.attraction_id, s.code, s.starts_at, s.ends_at, s.sales_cutoff_at, s.available_count,
                       t.code AS ticket_code, t.name, t.unit_price_fen, t.refund_rule, t.refund_policy_code
                FROM visit_sessions s LEFT JOIN session_ticket_types t ON t.session_id = s.id
                    AND t.refund_policy_code IN ('FULL_REFUND_BEFORE_START','NO_REFUND')
                WHERE s.attraction_id IN (:ids) AND s.starts_at >= :first AND s.starts_at <= :last
                ORDER BY s.starts_at, s.code, t.id
                """).param("ids", ids).param("first", first.atStartOfDay())
                .param("last", through.atTime(23, 59, 59, 999_999_000))
                .query(rs -> {
                    var byCode = new LinkedHashMap<String, Slot>();
                    while (rs.next()) {
                        String code = rs.getString("code");
                        Slot slot = byCode.get(code);
                        if (slot == null) {
                            slot = new Slot(rs.getLong("attraction_id"), code, readTicketingTime(rs, "starts_at"),
                                    readTicketingTime(rs, "ends_at"), readTicketingTime(rs, "sales_cutoff_at"),
                                    rs.getInt("available_count"), new ArrayList<>());
                            byCode.put(code, slot);
                        }
                        String ticket = rs.getString("ticket_code");
                        if (ticket != null) slot.types().add(new TicketType(ticket, rs.getString("name"),
                                rs.getInt("unit_price_fen"), rs.getString("refund_rule"), rs.getString("refund_policy_code")));
                    }
                    return byCode.values();
                });
        var schedule = new Schedule();
        if (slots.isEmpty()) return schedule;
        var utc = now.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
        var end = slots.stream().map(Slot::end).max(Comparator.naturalOrder()).orElseThrow();
        var intervals = new HashMap<Long, List<Restrictions.Interval>>();
        jdbc.sql("""
                SELECT attraction_id, kind, starts_at, ends_at FROM attraction_closures
                WHERE attraction_id IN (:ids) AND starts_at < :end AND ends_at > :first AND ends_at > :now
                  AND published_at_utc <= :utc AND (reopened_at_utc IS NULL OR reopened_at_utc > :utc)
                ORDER BY starts_at, ends_at
                """).param("ids", ids).param("end", end.toLocalDateTime()).param("first", first.atStartOfDay())
                .param("now", now.toLocalDateTime()).param("utc", utc).query(rs -> {
                    intervals.computeIfAbsent(rs.getLong("attraction_id"), ignored -> new ArrayList<>())
                            .add(new Restrictions.Interval(rs.getString("kind"), readTicketingTime(rs, "starts_at"),
                                    readTicketingTime(rs, "ends_at")));
                });
        for (var slot : slots) {
            var key = new Key(slot.site(), slot.start().toLocalDate());
            schedule.sessions.computeIfAbsent(key, ignored -> new ArrayList<>())
                    .add(slot.evaluate(now, intervals.getOrDefault(slot.site(), List.of())));
        }
        return schedule;
    }

    private static class Schedule {
        private final Map<Key, List<Session>> sessions = new HashMap<>();

        Day day(long site, LocalDate date) {
            var slots = sessions.getOrDefault(new Key(site, date), List.of());
            var available = slots.stream().filter(slot -> slot.available() > 0).toList();
            if (!available.isEmpty()) {
                var cheapest = available.stream().min(Comparator.comparingInt(Session::minPriceFen)).orElseThrow();
                return new Day(date, "AVAILABLE", available.size(), available.stream().mapToLong(Session::available).sum(),
                        cheapest.minPriceFen(), cheapest.freeTicketName(), null, slots);
            }
            var reasons = slots.stream().map(Session::status).distinct().toList();
            var reason = switch (reasons.size()) {
                case 0 -> "NO_SESSION";
                case 1 -> reasons.get(0);
                default -> "UNAVAILABLE";
            };
            var next = date.plusDays(1).datesUntil(date.plusDays(LOOKAHEAD + 1))
                    .filter(d -> sessions.getOrDefault(new Key(site, d), List.of())
                            .stream().anyMatch(slot -> slot.available() > 0)).findFirst().orElse(null);
            return new Day(date, reason, 0, 0, null, null, next, slots);
        }
    }
}
