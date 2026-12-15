package cn.edu.sunshine.ticketbooking.catalog;

import java.util.List;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class TicketTypeCatalog {
    private final VisitSessionReader sessions;
    private final JdbcClient jdbc;

    TicketTypeCatalog(VisitSessionReader sessions, JdbcClient jdbc) {
        this.sessions = sessions;
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public Options options(String code) {
        if (!VisitSessionCode.isValid(code)) {
            throw TicketingException.invalid("场次编号格式无效");
        }
        VisitSession session = sessions.findByCode(code).orElseThrow(() -> TicketingException.notFound("场次不存在"));
        List<TicketType> types = jdbc.sql("""
                SELECT t.code, t.name, t.unit_price_fen, t.refund_rule, t.refund_policy_code
                FROM session_ticket_types t JOIN visit_sessions s ON s.id = t.session_id
                WHERE s.code = :code ORDER BY t.id
                """)
                .param("code", code)
                .query(TicketType.class)
                .list();
        return new Options(code, session.quota(), types);
    }

    /** Called under the booking transaction's session-row lock. */
    public Selection lockSelection(long sessionId, String ticketTypeCode) {
        return jdbc.sql("""
                SELECT a.name AS attraction_name, t.code, t.name, t.unit_price_fen, t.refund_rule,
                       t.refund_policy_code
                FROM session_ticket_types t
                JOIN visit_sessions s ON t.session_id = s.id
                JOIN attractions a ON s.attraction_id = a.id
                WHERE t.session_id = :id AND t.code = :code
                FOR UPDATE OF t FOR SHARE OF a
                """)
                .param("id", sessionId)
                .param("code", ticketTypeCode)
                .query(Selection.class)
                .optional()
                .orElseThrow(() -> TicketingException.notFound("该场次没有此票种"));
    }

    public record Options(String sessionCode, VisitSession.Quota quota, List<TicketType> ticketTypes) { }
    public record TicketType(String code, String name, int unitPriceFen, String refundRule, String refundPolicyCode) { }
    public record Selection(String attractionName, String code, String name, int unitPriceFen, String refundRule,
                            String refundPolicyCode) { }
}
