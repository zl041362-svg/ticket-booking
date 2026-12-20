package cn.edu.sunshine.ticketbooking.catalog;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

class AmapNearbyClientTest {
    private final ObjectMapper json = new ObjectMapper();
    private final NearbyPlaces.Query query = NearbyPlaces.Query.parse("DINING","1000","DISTANCE","1");
    private final ReferencePoints.Point point = new ReferencePoints.Point(
            new BigDecimal("110.000001"),new BigDecimal("23.000001"),"GCJ-02","测试",true,1,null);

    @Test void requestParametersAndNoUnapprovedCall() {
        var uri = AmapNearbyClient.uri(point,query,"not-a-real-key");
        assertThat(uri.getHost()).isEqualTo("restapi.amap.com");
        assertThat(uri.getPath()).isEqualTo("/v5/place/around");
        assertThat(uri.getQuery()).contains("location=110.000001,23.000001","types=050000","radius=1000",
                "sortrule=distance","page_size=10","page_num=1");
        assertThat(AmapNearbyClient.uri(point,NearbyPlaces.Query.parse("LODGING","5000","RECOMMENDED","2"),"x").getQuery())
                .contains("types=100000","radius=5000","sortrule=weight","page_num=2");
        assertThat(new AmapNearbyClient(json,Clock.systemUTC(),"x",false,100).search(point,query).status())
                .isEqualTo("UNAVAILABLE");
        assertThat(new AmapNearbyClient(json,Clock.systemUTC(),"x",true,0).search(point,query).status())
                .isEqualTo("UNAVAILABLE");
    }

    @Test void normalizeActualProviderShapeAndIgnoreExtraFields() throws Exception {
        var response = json.readTree("""
            {"status":"1","infocode":"10000","pois":[
              {"id":"A","name":"商户甲","typecode":"050100","address":"示例路","distance":"800","business":{"rating":"5"}},
              {"id":"B","name":"商户乙","typecode":"050200","address":[],"distance":"250"},
              {"id":"B","name":"重复","distance":"300"},
              {"id":"C","name":"商户丙","distance":[]},
              {"id":"D","name":"异类","typecode":"100100","distance":"30"},
              {"id":"E","name":"范围外","distance":"1001"},
              {"id":"F","name":[],"distance":"50"}]}
            """);
        var page = AmapNearbyClient.parse(response,query);
        assertThat(page.items()).extracting(NearbyPlaces.Place::id).containsExactly("B","A","C");
        assertThat(page.items().get(0).address()).isNull();
        assertThat(page.items().get(2).distanceMeters()).isNull();
        assertThat(json.writeValueAsString(page)).doesNotContain("rating","business","typecode");
    }

    @Test void serviceCodesAndMalformedResult() throws Exception {
        for (String code : new String[]{"10003","10004","10010","10019","10020","10021","10044"})
            assertThat(AmapNearbyClient.parse(json.readTree("{\"status\":\"0\",\"infocode\":\""+code+"\"}"),query).status())
                    .isEqualTo("LIMITED");
        assertThat(AmapNearbyClient.parse(json.readTree("{\"status\":\"0\",\"infocode\":\"10001\"}"),query).status())
                .isEqualTo("UNAVAILABLE");
        assertThat(AmapNearbyClient.parse(json.readTree("{\"status\":\"1\",\"pois\":[]}"),query).status())
                .isEqualTo("EMPTY");
        assertThat(AmapNearbyClient.parse(json.readTree("{\"status\":\"1\"}"),query).status())
                .isEqualTo("UNAVAILABLE");
    }

    @Test void actualLoopbackTransportIncludingDelayedBody() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.createContext("/normal", exchange -> {
            byte[] bytes = "{\"status\":\"1\",\"pois\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200,bytes.length);
            try (var body = exchange.getResponseBody()) { body.write(bytes); }
        });
        server.createContext("/limit", exchange -> { exchange.sendResponseHeaders(429,-1); exchange.close(); });
        server.createContext("/slow", exchange -> {
            exchange.sendResponseHeaders(200,0);
            try (var body=exchange.getResponseBody()) {
                body.write('{'); body.flush();
                Thread.sleep(5000);
            } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
        });
        server.start();
        var client = new AmapNearbyClient(json,Clock.systemUTC(),"",false,0);
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        try {
            assertThat(client.fetch(URI.create(base+"/normal"),query).status()).isEqualTo("EMPTY");
            assertThat(client.fetch(URI.create(base+"/limit"),query).status()).isEqualTo("LIMITED");
            long start = System.nanoTime();
            assertThat(client.fetch(URI.create(base+"/slow"),query).status()).isEqualTo("TIMEOUT");
            assertThat((System.nanoTime()-start)/1_000_000).isLessThan(3500);
        } finally { server.stop(0); executor.shutdownNow(); }
    }
}
