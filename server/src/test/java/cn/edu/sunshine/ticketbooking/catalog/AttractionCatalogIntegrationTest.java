package cn.edu.sunshine.ticketbooking.catalog;

import cn.edu.sunshine.ticketbooking.catalog.SessionQuotaCommands.NewSession;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:mysql://127.0.0.1:3306/ticket_booking_test",
        "ticketing.close.scan-enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("local")
@EnabledIfEnvironmentVariable(named = "TICKET_BOOKING_VERIFY_DB", matches = "true")
@Transactional
class AttractionCatalogIntegrationTest {
    private static final String PATH = "/api/v1/attractions";
    private static final String GORGE_CODE = "QA-CATALOG-GORGE";
    private static final String PAVILION_CODE = "QA-CATALOG-PAVILION";

    @Autowired private MockMvc mvc;
    @Autowired private JdbcClient jdbc;
    @Autowired private SessionQuotaCommands quota;

    @BeforeEach
    void createCatalogFixture() {
        jdbc.sql("""
                INSERT INTO attractions (code, name, region, description, notice, refund_rule)
                VALUES (:gorge, '星泉峡谷%_步道', '岚栖县', '沿溪步行', '雨天关闭', '开场前申请整单退票'),
                       (:pavilion, '星泉峡谷观景亭', '云杉县', '山顶观景', '保持安静', '按票种规则办理')
                """).param("gorge", GORGE_CODE).param("pavilion", PAVILION_CODE).update();
        long gorge = jdbc.sql("SELECT id FROM attractions WHERE code = :code").param("code", GORGE_CODE)
                .query(Long.class).single();
        createSlot(gorge, "QA-CATALOG-AFTERNOON", LocalDateTime.parse("2030-03-04T13:00:00"), 6);
        createSlot(gorge, "QA-CATALOG-MORNING", LocalDateTime.parse("2030-03-04T09:00:00"), 4);
    }

    @Test
    void searchesByNameAndRegionAndTreatsSqlWildcardsAsText() throws Exception {
        mvc.perform(get(PATH).param("keyword", " 星泉峡谷 "))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[1].sessions.length()").value(0));
        mvc.perform(get(PATH).param("keyword", "%_"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].code").value(GORGE_CODE));
        mvc.perform(get(PATH).param("keyword", "云杉县"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].code").value(PAVILION_CODE));
        mvc.perform(get(PATH).param("keyword", "无匹配目录验收词"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void returnsDetailsAndBeijingSlotsWithCurrentQuota() throws Exception {
        mvc.perform(get(PATH + "/{code}", GORGE_CODE))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.region").value("岚栖县"))
                .andExpect(jsonPath("$.description").value("沿溪步行"))
                .andExpect(jsonPath("$.notice").value("雨天关闭"))
                .andExpect(jsonPath("$.refundRule").value("开场前申请整单退票"))
                .andExpect(jsonPath("$.sessions.length()").value(2))
                .andExpect(jsonPath("$.sessions[0].sessionCode").value("QA-CATALOG-MORNING"))
                .andExpect(jsonPath("$.sessions[0].startsAt").value("2030-03-04T09:00:00+08:00"))
                .andExpect(jsonPath("$.sessions[0].salesCutoffAt").value("2030-03-04T08:55:00+08:00"))
                .andExpect(jsonPath("$.sessions[0].quota.capacity").value(4))
                .andExpect(jsonPath("$.sessions[0].quota.available").value(4))
                .andExpect(jsonPath("$.sessions[0].quota.reserved").value(0))
                .andExpect(jsonPath("$.sessions[0].quota.sold").value(0));
        mvc.perform(get(PATH + "/{code}", "NONEXISTENT-CATALOG-CODE"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
        mvc.perform(get(PATH + "/{code}", "invalid"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_INPUT"));
    }

    private void createSlot(long attraction, String code, LocalDateTime start, int capacity) {
        quota.create(new NewSession(code, attraction, start, start.plusHours(1), start.minusMinutes(5), capacity,
                "m12-catalog-test"));
    }
}
