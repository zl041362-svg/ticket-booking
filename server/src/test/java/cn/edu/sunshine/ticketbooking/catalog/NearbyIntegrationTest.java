package cn.edu.sunshine.ticketbooking.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:mysql://127.0.0.1:3306/ticket_booking_test",
        "ticketing.close.scan-enabled=false",
        "ticketing.nearby.mode=fixture",
        "TICKET_ADMIN_USERNAME=m21_it_admin",
        "TICKET_ADMIN_PASSWORD=Integration-only-M21-Admin-42"
})
@AutoConfigureMockMvc
@ActiveProfiles("local")
@EnabledIfEnvironmentVariable(named = "TICKET_BOOKING_VERIFY_DB", matches = "true")
@Transactional
class NearbyIntegrationTest {
    private static final String SITE = "QA-NEARBY-A";
    private static final String OTHER = "QA-NEARBY-B";
    private static final String ADMIN = "/api/v1/admin/attractions/" + SITE + "/reference-point";
    private static final String PUBLIC = "/api/v1/attractions/" + SITE + "/nearby";
    @Autowired MockMvc mvc;
    @Autowired JdbcClient db;
    @Autowired ObjectMapper json;
    @Autowired ReferencePoints points;
    @Autowired AmapNearbyClient amap;
    private String token;

    @BeforeEach
    void prepare() throws Exception {
        assertThat(db.sql("SELECT DATABASE()").query(String.class).single()).isEqualTo("ticket_booking_test");
        db.sql("INSERT INTO attractions(code,name) VALUES (?, '虚构周边甲'), (?, '虚构周边乙')")
                .params(SITE, OTHER).update();
        var login = mvc.perform(post("/api/v1/admin/auth/login").contentType(APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("username","m21_it_admin","password","Integration-only-M21-Admin-42"))))
                .andExpect(status().isOk());
        token = "Bearer " + read(login).path("token").asText();
    }

    private JsonNode read(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsByteArray());
    }

    private ResultActions set(String url, String auth, String body) throws Exception {
        var req = put(url).contentType(APPLICATION_JSON).content(body);
        if (auth != null) req.header("Authorization", auth);
        return mvc.perform(req);
    }

    private String point(long version) {
        return """
                {"enabled":true,"version":%d,"longitude":110.123456,"latitude":23.123456,
                "coordinateSystem":"GCJ-02","source":"仅用于模拟测试的坐标"}
                """.formatted(version);
    }

    private void configure() throws Exception {
        set(ADMIN, token, point(0)).andExpect(status().isOk()).andExpect(jsonPath("$.version").value(1));
    }

    @Test void authorizationAndUnconfigured() throws Exception {
        mvc.perform(get(ADMIN)).andExpect(status().isUnauthorized());
        set(ADMIN,null,point(0)).andExpect(status().isUnauthorized());
        mvc.perform(get(ADMIN).header("Authorization",token)).andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false)).andExpect(jsonPath("$.version").value(0));
        mvc.perform(get(PUBLIC)).andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.status").value("NO_REFERENCE"));
        // Unknown attraction is distinct from a valid but unconfigured attraction.
        mvc.perform(get("/api/v1/attractions/NO-SUCH-SITE/nearby")).andExpect(status().isNotFound());
    }

    @Test void configurationVersionAndIsolation() throws Exception {
        configure();
        set(ADMIN,token,point(0)).andExpect(status().isConflict());
        var saved = read(mvc.perform(get(ADMIN).header("Authorization",token)).andExpect(status().isOk()));
        assertThat(saved.path("longitude").decimalValue()).isEqualByComparingTo("110.123456");
        assertThat(saved.path("coordinateSystem").asText()).isEqualTo("GCJ-02");
        assertThat(saved.path("updatedAt").asText()).endsWith("Z");
        mvc.perform(get("/api/v1/attractions/"+OTHER+"/nearby")).andExpect(jsonPath("$.status").value("NO_REFERENCE"));
        set(ADMIN,token,"{\"enabled\":false,\"version\":1}").andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false)).andExpect(jsonPath("$.version").value(2));
        mvc.perform(get(PUBLIC)).andExpect(jsonPath("$.status").value("NO_REFERENCE"));
    }

    @Test void invalidInputsAreRejected() throws Exception {
        for (String body : new String[]{point(0).replace("110.123456","181"),
                point(0).replace("23.123456","90.01"),point(0).replace("110.123456","1.1234567"),
                point(0).replace("GCJ-02","WGS84"),point(0).replace("仅用于模拟测试的坐标",""),
                point(0).replace("\"version\":0","\"version\":-1")})
            set(ADMIN,token,body).andExpect(status().isBadRequest());
        for (String query : new String[]{"radius=2000","category=SHOP","sort=UNKNOWN","page=0","page=21","page=1.5"})
            mvc.perform(get(PUBLIC+"?"+query)).andExpect(status().isBadRequest());
    }

    @Test void allFilterCombinationsAndPagination() throws Exception {
        configure();
        for (String category : new String[]{"DINING","LODGING"})
            for (int radius : new int[]{1000,3000,5000})
                for (String sort : new String[]{"RECOMMENDED","DISTANCE"}) {
                    var result = read(mvc.perform(get(PUBLIC).param("category",category)
                            .param("radius",String.valueOf(radius)).param("sort",sort))
                            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("OK"))
                            .andExpect(jsonPath("$.simulated").value(true)).andExpect(jsonPath("$.copyAllowed").value(true)));
                    assertThat(result.path("radius").asInt()).isEqualTo(radius);
                    assertThat(result.path("category").asText()).isEqualTo(category);
                    int last = -1;
                    for (var item : result.path("items")) {
                        assertThat(item.path("name").asText()).contains("模拟");
                        int distance = item.path("distanceMeters").asInt();
                        assertThat(distance).isBetween(0,radius);
                        if (sort.equals("DISTANCE")) assertThat(distance).isGreaterThanOrEqualTo(last);
                        last = distance;
                    }
                }
        var first = read(mvc.perform(get(PUBLIC).param("radius","5000")).andExpect(status().isOk()));
        var second = read(mvc.perform(get(PUBLIC).param("radius","5000").param("page","2")).andExpect(status().isOk()));
        assertThat(first.path("items").size()).isEqualTo(10);
        assertThat(first.path("hasMore").asBoolean()).isTrue();
        assertThat(second.path("items").size()).isEqualTo(2);
        assertThat(second.path("hasMore").asBoolean()).isFalse();
        assertThat(first.path("items").get(0).path("id").asText())
                .isNotEqualTo(second.path("items").get(0).path("id").asText());
    }

    @Test void fixtureFailuresAndMissingFields() throws Exception {
        configure();
        var q = NearbyPlaces.Query.parse("DINING","3000","RECOMMENDED","1");
        for (String scenario : new String[]{"empty","limited","unavailable","timeout"}) {
            long start = System.nanoTime();
            var result = new NearbyPlaces(points,amap,"fixture",scenario,false).search(SITE,q);
            assertThat(result.status()).isEqualTo(scenario.toUpperCase(java.util.Locale.ROOT));
            assertThat(result.items()).isEmpty();
            assertThat((System.nanoTime()-start)/1_000_000).isLessThan(4000);
        }
        var missing = new NearbyPlaces(points,amap,"fixture","missing",false).search(SITE,q);
        assertThat(missing.items().get(0).address()).isNull();
        assertThat(missing.items().get(0).distanceMeters()).isNull();
        assertThat(new NearbyPlaces(points,amap,"disabled","normal",false).search(SITE,q).status())
                .isEqualTo("UNAVAILABLE");
    }
}
