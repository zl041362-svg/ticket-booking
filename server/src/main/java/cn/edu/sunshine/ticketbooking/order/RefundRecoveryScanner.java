package cn.edu.sunshine.ticketbooking.order;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 退款恢复扫描器：唯一执行入口。每笔独立事务；渠道模拟失败转终态补偿，其他异常保持 REFUNDING 等待重试。
 * 开关 ticketing.refund.scan-enabled（默认 true）只控制自动扫描，测试仍可直接调用 scanOnce()。
 */
@Component
class RefundRecoveryScanner {
    private static final Logger LOG = LoggerFactory.getLogger(RefundRecoveryScanner.class);
    private static final int BATCH = 100;

    private final RefundExecutionService execution;
    private final JdbcClient jdbc;
    private final Environment environment;

    RefundRecoveryScanner(RefundExecutionService execution, JdbcClient jdbc, Environment environment) {
        this.execution = execution;
        this.jdbc = jdbc;
        this.environment = environment;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        if (enabled()) {
            scanOnce();
        }
    }

    @Scheduled(fixedDelayString = "${ticketing.refund.scan-interval-ms:5000}")
    public void scheduledScan() {
        if (enabled()) {
            scanOnce();
        }
    }

    boolean enabled() {
        return Boolean.parseBoolean(environment.getProperty("ticketing.refund.scan-enabled", "true"));
    }

    void scanOnce() {
        reportDataGaps();
        for (Long id : execution.dueApplicationIds(BATCH)) {
            try {
                execution.execute(id);
            } catch (RefundInjection.RefundChannelFailure failure) {
                try {
                    execution.compensate(id);
                } catch (RuntimeException error) {
                    LOG.error("退款申请 {} 渠道失败补偿未提交，下次扫描重试", id, error);
                }
            } catch (RuntimeException error) {
                LOG.warn("退款申请 {} 执行失败，订单保持 REFUNDING 等待下次扫描", id, error);
            }
        }
    }

    /** 数据缺口只告警，不自动改写状态（契约 §8.2）。 */
    private void reportDataGaps() {
        long refundingWithoutApproval = jdbc.sql("""
                SELECT COUNT(*) FROM ticket_orders o
                WHERE o.status = 'REFUNDING'
                  AND NOT EXISTS (SELECT 1 FROM refund_requests r
                                  WHERE r.order_id = o.id AND r.status = 'APPROVED')
                """).query(Long.class).single();
        long reviewingWithoutPending = jdbc.sql("""
                SELECT COUNT(*) FROM ticket_orders o
                WHERE o.status = 'REFUND_REVIEWING'
                  AND NOT EXISTS (SELECT 1 FROM refund_requests r
                                  WHERE r.order_id = o.id AND r.status = 'PENDING_REVIEW')
                """).query(Long.class).single();
        long paidWithApproved = jdbc.sql("""
                SELECT COUNT(*) FROM ticket_orders o JOIN refund_requests r ON r.order_id = o.id
                WHERE o.status = 'PAID' AND r.status IN ('APPROVED', 'SUCCEEDED')
                """).query(Long.class).single();
        if (refundingWithoutApproval + reviewingWithoutPending + paidWithApproved > 0) {
            LOG.error("退款数据缺口：REFUNDING 无 APPROVED={}，REFUND_REVIEWING 无待审申请={}，PAID 有已批准申请={}",
                    refundingWithoutApproval, reviewingWithoutPending, paidWithApproved);
        }
    }
}
