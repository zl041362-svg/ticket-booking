package cn.edu.sunshine.ticketbooking.order;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import static cn.edu.sunshine.ticketbooking.order.TicketOrderRepository.TICKETING_ZONE;

@Repository
class MockPaymentRepository {
    private final JdbcClient jdbc;

    MockPaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<AppliedPayment> findByRequest(long accountId, String requestId) {
        return jdbc.sql("""
                SELECT order_id, amount_fen FROM mock_payments
                WHERE account_id = :account AND request_id = :request
                """)
                .param("account", accountId)
                .param("request", requestId)
                .query((row, index) -> new AppliedPayment(row.getLong("order_id"), row.getLong("amount_fen")))
                .optional();
    }

    Optional<OrderIssuance.Payment> paymentForOrder(String orderNo) {
        return jdbc.sql("""
                SELECT p.payment_no, p.amount_fen, p.paid_at_utc FROM mock_payments p
                JOIN ticket_orders o ON o.id = p.order_id WHERE o.order_no = :number
                """).param("number", orderNo)
                .query((row, index) -> new OrderIssuance.Payment(row.getString("payment_no"),
                        "SUCCEEDED", row.getLong("amount_fen"),
                        row.getObject("paid_at_utc", LocalDateTime.class).atOffset(ZoneOffset.UTC)
                                .atZoneSameInstant(TICKETING_ZONE).toOffsetDateTime()))
                .optional();
    }

    List<OrderIssuance.Ticket> ticketsForOrder(TicketOrder order) {
        return jdbc.sql("""
                SELECT t.ticket_code, t.status, t.ordinal FROM electronic_tickets t
                JOIN ticket_orders o ON o.id = t.order_id WHERE o.order_no = :number ORDER BY t.ordinal
                """).param("number", order.orderNo())
                .query((row, index) -> new OrderIssuance.Ticket(row.getString("ticket_code"),
                        row.getString("status"), order.attractionName(), order.startsAt(), order.endsAt(),
                        row.getInt("ordinal"), false, false, null, null, null, null,List.of()))
                .list();
    }

    void insertPayment(long orderId, long accountId, String requestId, String number,
                       long amountFen, LocalDateTime now) {
        jdbc.sql("""
                INSERT INTO mock_payments (order_id, account_id, request_id, payment_no, amount_fen, paid_at_utc)
                VALUES (:order, :account, :request, :number, :amount, :time)
                """)
                .param("order", orderId)
                .param("account", accountId)
                .param("request", requestId)
                .param("number", number)
                .param("amount", amountFen)
                .param("time", now)
                .update();
    }

    void insertTicket(long orderId, int ordinal, String code, LocalDateTime now) {
        jdbc.sql("""
                INSERT INTO electronic_tickets (order_id, ordinal, ticket_code, status, issued_at_utc)
                VALUES (:order, :ordinal, :code, 'UNUSED', :time)
                """)
                .param("order", orderId)
                .param("ordinal", ordinal)
                .param("code", code)
                .param("time", now)
                .update();
    }

    void recordIssuance(long orderId, int quantity) {
        int updated = jdbc.sql("""
                INSERT INTO electronic_ticket_events (ticket_id, event_kind, occurred_at_utc)
                SELECT id, 'ISSUED', issued_at_utc FROM electronic_tickets WHERE order_id = :order
                """).param("order", orderId).update();
        if (updated != quantity) {
            throw new IllegalStateException("凭证发行流水数量异常");
        }
    }

    record AppliedPayment(long orderId, long amountFen) { }
}
