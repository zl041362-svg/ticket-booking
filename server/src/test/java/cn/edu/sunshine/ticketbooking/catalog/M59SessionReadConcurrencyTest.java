package cn.edu.sunshine.ticketbooking.catalog;

import java.util.ArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:mysql://127.0.0.1:3306/ticket_booking_test",
        "spring.datasource.hikari.maximum-pool-size=5", "ticketing.close.scan-enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("local")
@EnabledIfEnvironmentVariable(named = "TICKET_BOOKING_VERIFY_DB", matches = "true")
class M59SessionReadConcurrencyTest {
    @Autowired MockMvc mvc;

    @Test
    void simultaneousSessionReadsDoNotExhaustConnections() throws Exception {
        int clients = 12;
        var pool = Executors.newFixedThreadPool(clients);
        var barrier = new CyclicBarrier(clients);
        try {
            var results = new ArrayList<java.util.concurrent.Future<Void>>();
            for (int client = 0; client < clients; client++) {
                results.add(pool.submit(() -> {
                    for (int round = 0; round < 10; round++) {
                        barrier.await(5, TimeUnit.SECONDS);
                        mvc.perform(get("/api/v1/sessions/DEMO-AM-001"))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.code").value("DEMO-AM-001"))
                                .andExpect(jsonPath("$.quota.available").isNumber())
                                .andExpect(jsonPath("$.restrictions").isArray());
                    }
                    return null;
                }));
            }
            for (var result : results) result.get(25, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }
}
