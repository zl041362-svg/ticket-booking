package cn.edu.sunshine.ticketbooking.catalog;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

@Service
class NearbyPlaces {
    static final int PAGE_SIZE = 10;
    static final int MAX_PAGE = 20;

    record Query(String category, int radius, String sort, int page) {
        static Query parse(String category, String radius, String sort, String page) {
            if (!Set.of("DINING", "LODGING").contains(category)
                    || !Set.of("1000", "3000", "5000").contains(radius)
                    || !Set.of("RECOMMENDED", "DISTANCE").contains(sort)
                    || !page.matches("[1-9][0-9]?") || Integer.parseInt(page) > MAX_PAGE) {
                throw TicketingException.invalid("周边类别、范围、排序或页码无效");
            }
            return new Query(category, Integer.parseInt(radius), sort, Integer.parseInt(page));
        }
        String typeCode() { return category.equals("DINING") ? "050000" : "100000"; }
        String label() { return category.equals("DINING") ? "餐饮" : "住宿"; }
    }

    record Place(String id, String name, String category, String address, Integer distanceMeters) {}
    record Page(String status, List<Place> items, boolean hasMore) {
        static Page failure(String status) { return new Page(status, List.of(), false); }
        static Page of(List<Place> items, boolean more) {
            return new Page(items.isEmpty() ? "EMPTY" : "OK", items, more);
        }
    }
    record Result(String attractionCode, String category, int radius, String sort, int page,
                  String status, String source, boolean simulated, boolean copyAllowed,
                  boolean hasMore, List<Place> items) {}

    private final ReferencePoints points;
    private final AmapNearbyClient amap;
    private final String mode;
    private final String fixtureScenario;
    private final boolean copyAllowed;

    NearbyPlaces(ReferencePoints points, AmapNearbyClient amap,
            @Value("${ticketing.nearby.mode:disabled}") String mode,
            @Value("${ticketing.nearby.fixture-scenario:normal}") String fixtureScenario,
            @Value("${ticketing.nearby.copy-allowed:false}") boolean copyAllowed) {
        this.points = points;
        this.amap = amap;
        this.mode = mode;
        this.fixtureScenario = fixtureScenario;
        this.copyAllowed = copyAllowed;
    }

    Result search(String code, Query query) {
        var point = points.read(code);
        boolean simulated = "fixture".equals(mode);
        String source = simulated ? "固定模拟样例（非真实商户）" :
                "amap".equals(mode) ? "高德地图" : "地点服务（未启用）";
        Page page;
        if (!point.enabled()) page = Page.failure("NO_REFERENCE");
        else if (simulated) page = fixture(query);
        else if ("amap".equals(mode)) page = amap.search(point, query);
        else page = Page.failure("UNAVAILABLE");
        return new Result(code, query.category(), query.radius(), query.sort(), query.page(),
                page.status(), source, simulated, simulated || copyAllowed, page.hasMore(), page.items());
    }

    private Page fixture(Query query) {
        switch (fixtureScenario) {
            case "empty": return Page.failure("EMPTY");
            case "limited": return Page.failure("LIMITED");
            case "unavailable": return Page.failure("UNAVAILABLE");
            case "timeout":
                try { Thread.sleep(2750); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                return Page.failure("TIMEOUT");
            default: break;
        }
        int[] distances = {900, 250, 730, 330, 650, 410, 1250, 1750, 2200, 2800, 3600, 4500};
        String[] dining = {"山间食堂", "溪畔小馆", "松林餐厅", "茶香小铺", "石桥家常菜", "竹里面馆"};
        String[] lodging = {"湖畔客栈", "山间旅舍", "松林民宿", "云栖旅店", "溪谷酒店", "竹影客房"};
        String[] labels = query.category().equals("DINING") ? dining : lodging;
        List<Place> all = new ArrayList<>();
        for (int i = 0; i < distances.length; i++) {
            if (distances[i] > query.radius()) continue;
            boolean missing = "missing".equals(fixtureScenario) && i == 0;
            all.add(new Place("fixture-" + query.category() + "-" + i,
                    labels[i % labels.length] + "（模拟 " + (i + 1) + "）", query.label(),
                    missing ? null : "虚构参考点周边示例地址 " + (i + 1), missing ? null : distances[i]));
        }
        if (query.sort().equals("DISTANCE"))
            all.sort(Comparator.comparing(Place::distanceMeters, Comparator.nullsLast(Comparator.naturalOrder())));
        int start = Math.min(all.size(), (query.page() - 1) * PAGE_SIZE);
        int end = Math.min(all.size(), start + PAGE_SIZE);
        return Page.of(List.copyOf(all.subList(start, end)), end < all.size());
    }
}
