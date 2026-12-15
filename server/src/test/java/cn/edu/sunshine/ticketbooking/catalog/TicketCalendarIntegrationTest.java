package cn.edu.sunshine.ticketbooking.catalog;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:mysql://127.0.0.1:3306/ticket_booking_test",
        "ticketing.close.scan-enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("local")
@EnabledIfEnvironmentVariable(named = "TICKET_BOOKING_VERIFY_DB", matches = "true")
@Transactional
class TicketCalendarIntegrationTest {
    private static final String SEARCH = "/api/v1/attractions/availability";
    private static final String MONTH = "/api/v1/attractions/QA-CAL-A/calendar";
    private static final String DATE = "2032-02-01";
    private static final Instant MIDNIGHT = Instant.parse("2032-01-31T16:00:00Z");
    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @MockitoBean Clock clock;

    @BeforeEach
    void fixtures() {
        when(clock.instant()).thenReturn(MIDNIGHT);
        jdbc.sql("""
                INSERT INTO attractions (code, name, region) VALUES
                ('QA-CAL-A','查票甲','月历测试区'), ('QA-CAL-B','查票乙','月历测试区'),
                ('QA-CAL-C','查票丙','月历测试区'), ('QA-CAL-D','查票丁','月历测试区')
                """).update();
        slot("A", "AM", DATE + "T09:00", 6, 8000, 5000);
        slot("A", "PM", DATE + "T13:00", 4, 10000, 7000);
    }

    private void slot(String site, String code, String start, int quota, int... prices) {
        var time = LocalDateTime.parse(start);
        String session = "QA-CAL-" + code;
        jdbc.sql("""
                INSERT INTO visit_sessions (attraction_id,code,starts_at,ends_at,sales_cutoff_at,capacity)
                SELECT id, ?, ?, ?, ?, ? FROM attractions WHERE code=?
                """).params(session, time, time.plusHours(2), time.minusHours(1), quota, "QA-CAL-" + site).update();
        for (int i = 0; i < prices.length; i++) {
            jdbc.sql("""
                    INSERT INTO session_ticket_types(session_id,code,name,unit_price_fen,refund_rule)
                    SELECT id, ?, ?, ?, '开场前可退' FROM visit_sessions WHERE code=?
                    """).params(i == 0 ? "ADULT" : "STUDENT", i == 0 ? "成人票" : "学生票", prices[i], session).update();
        }
    }

    private ResultActions today() throws Exception {
        return mvc.perform(get(SEARCH).param("keyword","查票甲")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"));
    }

    private ResultActions month() throws Exception {
        return mvc.perform(get(MONTH).param("month","2032-02")).andExpect(status().isOk())
                .andExpect(jsonPath("$.days.length()").value(29));
    }

    @Test
    void sharedQuotaAndSameTypeAlternativesReflectSalesRestockAndRepricing() throws Exception {
        today().andExpect(jsonPath("$.items[0].available").value(10))
                .andExpect(jsonPath("$.items[0].minPriceFen").value(5000))
                .andExpect(jsonPath("$.items[0].nextAvailableDate").value(nullValue()));
        month().andExpect(jsonPath("$.days[0].availableSessionCount").value(2))
                .andExpect(jsonPath("$.days[0].available").value(10))
                .andExpect(jsonPath("$.days[0].sessions[0].available").value(6))
                .andExpect(jsonPath("$.days[0].sessions[1].available").value(4))
                .andExpect(jsonPath("$.days[0].sessions[0].ticketTypes[1].code").value("STUDENT"))
                .andExpect(jsonPath("$.days[0].sessions[1].ticketTypes[1].code").value("STUDENT"))
                .andExpect(jsonPath("$.days[0].sessions[1].ticketTypes[1].unitPriceFen").value(7000))
                .andExpect(jsonPath("$.days[0].sessions[1].ticketTypes[1].refundPolicyCode").value("FULL_REFUND_BEFORE_START"));
        jdbc.sql("UPDATE visit_sessions SET sold_count=6 WHERE code='QA-CAL-AM'").update();
        today().andExpect(jsonPath("$.items[0].available").value(4))
                .andExpect(jsonPath("$.items[0].minPriceFen").value(7000));
        jdbc.sql("UPDATE visit_sessions SET reserved_count=3,sold_count=1 WHERE code='QA-CAL-PM'").update();
        today().andExpect(jsonPath("$.items[0].status").value("SOLD_OUT"))
                .andExpect(jsonPath("$.items[0].minPriceFen").value(nullValue()));
        jdbc.sql("UPDATE visit_sessions SET sold_count=0 WHERE code='QA-CAL-PM'").update();
        jdbc.sql("""
                UPDATE session_ticket_types t JOIN visit_sessions s ON t.session_id=s.id
                SET t.unit_price_fen=0 WHERE s.code='QA-CAL-PM' AND t.code='STUDENT'
                """).update();
        today().andExpect(jsonPath("$.items[0].available").value(1))
                .andExpect(jsonPath("$.items[0].freeTicketName").value("学生票"));
        month().andExpect(jsonPath("$.days[0].minPriceFen").value(0))
                .andExpect(jsonPath("$.days[0].freeTicketName").value("学生票"));
    }

    @Test
    void futurePublishedRestrictionsOverlapHalfOpenSessionsAndReopen() throws Exception {
        jdbc.sql("""
                INSERT INTO attraction_closures(attraction_id,kind,starts_at,ends_at,published_at_utc,reason,notice,version)
                SELECT id,'SALES_PAUSE','2032-02-01 09:00','2032-02-01 13:00','2032-01-31 16:00','检修','通知',1
                FROM attractions WHERE code='QA-CAL-A'
                """).update();
        today().andExpect(jsonPath("$.items[0].available").value(4));
        jdbc.sql("""
                INSERT INTO attraction_closures(attraction_id,kind,starts_at,ends_at,published_at_utc,reason,notice,version)
                SELECT id,'TEMPORARY_CLOSURE','2032-02-01 11:00','2032-02-01 15:00','2032-01-31 16:00','检修','通知',2
                FROM attractions WHERE code='QA-CAL-A'
                """).update();
        month().andExpect(jsonPath("$.days[0].status").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.days[0].sessions[0].status").value("SALES_PAUSED"))
                .andExpect(jsonPath("$.days[0].sessions[1].status").value("TEMPORARY_CLOSURE"))
                .andExpect(jsonPath("$.days[0].available").value(0));
        jdbc.sql("""
                UPDATE attraction_closures SET starts_at='2032-02-01 08:00'
                WHERE version=2 AND attraction_id=(SELECT id FROM attractions WHERE code='QA-CAL-A')
                """).update();
        today().andExpect(jsonPath("$.items[0].status").value("TEMPORARY_CLOSURE"));
        jdbc.sql("""
                UPDATE attraction_closures SET reopened_at_utc='2032-01-31 16:00'
                WHERE attraction_id=(SELECT id FROM attractions WHERE code='QA-CAL-A')
                """).update();
        today().andExpect(jsonPath("$.items[0].available").value(10));
    }

    @Test
    void beijingDayAndExactCutoff() throws Exception {
        when(clock.instant()).thenReturn(MIDNIGHT.minusNanos(1000));
        today().andExpect(jsonPath("$.date").value("2032-01-31"))
                .andExpect(jsonPath("$.items[0].nextAvailableDate").value(DATE));
        when(clock.instant()).thenReturn(MIDNIGHT);
        today().andExpect(jsonPath("$.today").value(DATE)).andExpect(jsonPath("$.date").value(DATE));
        when(clock.instant()).thenReturn(MIDNIGHT.plusSeconds(8 * 3600));
        month().andExpect(jsonPath("$.days[0].sessions[0].status").value("SALES_CLOSED"))
                .andExpect(jsonPath("$.days[0].available").value(4));
        when(clock.instant()).thenReturn(MIDNIGHT.plusSeconds(12 * 3600));
        today().andExpect(jsonPath("$.items[0].status").value("SALES_CLOSED"));
    }

    @Test
    void nearestDayIncludesDayThirtyButNotThirtyOneAndSkipsMissingTypes() throws Exception {
        slot("A","NONE","2032-02-03T09:00", 3);
        slot("A","NEXT","2032-03-04T09:00", 1, 500);
        month().andExpect(jsonPath("$.days[1].status").value("NO_SESSION"))
                .andExpect(jsonPath("$.days[1].nextAvailableDate").value(nullValue()))
                .andExpect(jsonPath("$.days[2].status").value("NO_TICKET_TYPE"))
                .andExpect(jsonPath("$.days[2].nextAvailableDate").value("2032-03-04"));
        mvc.perform(get(SEARCH).param("keyword","查票甲").param("date","2032-02-03"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].nextAvailableDate").value("2032-03-04"));
        mvc.perform(get(MONTH).param("month","2032-04")).andExpect(status().isOk())
                .andExpect(jsonPath("$.days.length()").value(30))
                .andExpect(jsonPath("$.days[?(@.status != 'NO_SESSION')]").isEmpty())
                .andExpect(jsonPath("$.days[29].sessions").isEmpty());
    }

    @Test
    void priceTiesSortByCodeAndUnknownPricesComeLast() throws Exception {
        slot("B","B",DATE + "T10:00", 2, 5000);
        slot("D","D",DATE + "T10:00", 1, 9000);
        mvc.perform(get(SEARCH).param("keyword","月历测试区").param("sort","PRICE_DESC"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].code").value("QA-CAL-D"))
                .andExpect(jsonPath("$.items[1].code").value("QA-CAL-A"))
                .andExpect(jsonPath("$.items[2].code").value("QA-CAL-B"))
                .andExpect(jsonPath("$.items[3].code").value("QA-CAL-C"));
        mvc.perform(get(SEARCH).param("keyword","月历测试区").param("sort","PRICE_ASC").param("availableOnly","true"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(3))
                .andExpect(jsonPath("$.items[0].code").value("QA-CAL-A"))
                .andExpect(jsonPath("$.items[2].code").value("QA-CAL-D"));
    }

    @Test
    void rejectsInvalidInputs() throws Exception {
        for (var date : new String[]{"2032-02-30", "2032-2-1", "2032-01-31"}) {
            mvc.perform(get(SEARCH).param("date", date)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_INPUT"))
                    .andExpect(jsonPath("$.detail").value("游玩日期无效"));
        }
        mvc.perform(get(MONTH).param("month","2032-13")).andExpect(status().isBadRequest());
        mvc.perform(get(SEARCH).param("availableOnly","maybe")).andExpect(status().isBadRequest());
        mvc.perform(get(SEARCH).param("sort","UNKNOWN")).andExpect(status().isBadRequest());
    }
}
