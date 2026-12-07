package cn.edu.sunshine.ticketbooking.report;

import java.sql.SQLException;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
public class ReportWriteGate {
    private final JdbcClient jdbc;

    ReportWriteGate(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // Take a shared lock before assigning business time and writing report facts.
    // It lives until commit or rollback. Ordinary writers can still run concurrently.
    @Transactional(propagation = Propagation.MANDATORY)
    public void enterWriter() {
        jdbc.sql("SELECT id FROM report_write_gate WHERE id = 1 FOR SHARE").query(Integer.class).single();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void enterClose() {
        try {
            jdbc.sql("SELECT id FROM report_write_gate WHERE id = 1 FOR UPDATE NOWAIT").query(Integer.class).single();
        } catch (DataAccessException error) {
            if (error.getMostSpecificCause() instanceof SQLException sql && sql.getErrorCode() == 3572) {
                throw TicketingException.conflict("REPORT_WRITERS_PENDING", "有票务事务尚未提交，请刷新后重试收盘");
            }
            throw error;
        }
    }
}
