package cn.edu.sunshine.ticketbooking.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.*;

import static cn.edu.sunshine.ticketbooking.catalog.NearbyPlaces.*;

/** One outbound request at a time per search, with no raw POI persistence or retries. */
@Component
class AmapNearbyClient {
    private static final String ENDPOINT = "https://restapi.amap.com/v5/place/around";
    private static final Duration WAIT = Duration.ofMillis(2800);
    private static final Set<String> LIMIT_CODES = Set.of("10003","10004","10010","10019","10020","10021","10044");
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final ObjectMapper json;
    private final Clock clock;
    private final String key;
    private final boolean authorized;
    private final int dailyLimit;
    private final Semaphore slots = new Semaphore(4);
    private LocalDate budgetDate;
    private int calls;

    AmapNearbyClient(ObjectMapper json, Clock clock,
            @Value("${ticketing.nearby.amap-key:}") String key,
            @Value("${ticketing.nearby.authorized:false}") boolean authorized,
            @Value("${ticketing.nearby.daily-limit:0}") int dailyLimit) {
        this.json = json;
        this.clock = clock;
        this.key = key;
        this.authorized = authorized;
        this.dailyLimit = dailyLimit;
    }

    Page search(ReferencePoints.Point point, Query query) {
        if (!authorized || key.isBlank() || dailyLimit <= 0) return Page.failure("UNAVAILABLE");
        if (!slots.tryAcquire()) return Page.failure("LIMITED");
        try {
            if (!takeBudget()) return Page.failure("LIMITED");
            return fetch(uri(point, query, key), query);
        } finally {
            slots.release();
        }
    }

    private synchronized boolean takeBudget() {
        LocalDate today = LocalDate.now(clock.withZone(ZoneId.of("Asia/Shanghai")));
        if (!today.equals(budgetDate)) { budgetDate = today; calls = 0; }
        if (calls >= dailyLimit) return false;
        calls++;
        return true;
    }

    static URI uri(ReferencePoints.Point point, Query query, String key) {
        return URI.create(ENDPOINT + "?key=" + URLEncoder.encode(key, StandardCharsets.UTF_8)
                + "&location=" + point.longitude().toPlainString() + "," + point.latitude().toPlainString()
                + "&types=" + query.typeCode() + "&radius=" + query.radius()
                + "&sortrule=" + (query.sort().equals("DISTANCE") ? "distance" : "weight")
                + "&page_size=" + PAGE_SIZE + "&page_num=" + query.page());
    }

    Page fetch(URI uri, Query query) {
        CompletableFuture<HttpResponse<byte[]>> future = null;
        try {
            var request = HttpRequest.newBuilder(uri).timeout(WAIT).GET().build();
            future = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
            var response = future.get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
            if (response.statusCode() == 429) return Page.failure("LIMITED");
            if (response.statusCode() != 200 || response.body().length > 512_000)
                return Page.failure("UNAVAILABLE");
            return parse(json.readTree(response.body()), query);
        } catch (TimeoutException ex) {
            return Page.failure("TIMEOUT");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return Page.failure("UNAVAILABLE");
        } catch (ExecutionException ex) {
            return Page.failure(ex.getCause() instanceof HttpTimeoutException ? "TIMEOUT" : "UNAVAILABLE");
        } catch (Exception ex) {
            // HTTP exceptions may include the secret-bearing URI. Never return or log their text.
            return Page.failure("UNAVAILABLE");
        } finally {
            if (future != null && !future.isDone()) future.cancel(true);
        }
    }

    static Page parse(JsonNode data, Query query) {
        if (data == null || !data.isObject()) return Page.failure("UNAVAILABLE");
        if (!"1".equals(data.path("status").asText())) {
            return Page.failure(LIMIT_CODES.contains(data.path("infocode").asText()) ? "LIMITED" : "UNAVAILABLE");
        }
        JsonNode pois = data.path("pois");
        if (!pois.isArray()) return Page.failure("UNAVAILABLE");
        List<Place> places = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (JsonNode poi : pois) {
            String id = optionalText(poi, "id");
            String name = optionalText(poi, "name");
            String type = optionalText(poi, "typecode");
            if (id == null || name == null || (type != null && !type.startsWith(query.typeCode().substring(0,2)))
                    || !ids.add(id)) continue;
            Integer distance = distance(poi.path("distance"));
            if (distance != null && distance > query.radius()) continue;
            places.add(new Place(id, name, query.label(), optionalText(poi, "address"), distance));
            if (places.size() == PAGE_SIZE) break;
        }
        if (query.sort().equals("DISTANCE"))
            places.sort(Comparator.comparing(Place::distanceMeters, Comparator.nullsLast(Comparator.naturalOrder())));
        return Page.of(List.copyOf(places), pois.size() >= PAGE_SIZE && query.page() < MAX_PAGE);
    }

    private static String optionalText(JsonNode object, String field) {
        JsonNode value = object.path(field);
        if (!value.isTextual()) return null;
        String text = value.asText().strip();
        return text.isEmpty() || text.length() > 500 ? null : text;
    }

    private static Integer distance(JsonNode value) {
        try {
            int result = Integer.parseInt(value.asText());
            return result >= 0 ? result : null;
        } catch (NumberFormatException ex) { return null; }
    }
}
