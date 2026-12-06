package cn.edu.sunshine.ticketbooking.order;

import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * M2.2 退款失败注入。只在 local/test 生效，默认 NONE；其他 profile 下非 NONE 直接拒绝启动。
 * CHANNEL_FAIL 持续生效（用于验证终态失败）；ROLLBACK_* 进程内一次性（用于验证整单原子回滚后仍可续跑）。
 */
@Component
class RefundInjection {
    private static final Logger LOG = LoggerFactory.getLogger(RefundInjection.class);

    enum Mode { NONE, CHANNEL_FAIL, ROLLBACK_AFTER_TICKETS, ROLLBACK_AFTER_QUOTA }

    private final boolean testAllowed;
    private final AtomicBoolean rollbackFired = new AtomicBoolean();
    private volatile Mode mode;

    RefundInjection(Environment environment) {
        this.testAllowed = Arrays.stream(environment.getActiveProfiles())
                .anyMatch(profile -> "local".equals(profile) || "test".equals(profile));
        String raw = environment.getProperty("ticketing.refund.injection", "NONE").trim().toUpperCase(Locale.ROOT);
        Mode configured;
        try {
            configured = Mode.valueOf(raw);
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException("ticketing.refund.injection 只能为 NONE/CHANNEL_FAIL/"
                    + "ROLLBACK_AFTER_TICKETS/ROLLBACK_AFTER_QUOTA", exception);
        }
        if (configured != Mode.NONE && !testAllowed) {
            throw new IllegalStateException("退款失败注入只允许在 local/test 环境开启");
        }
        if (configured != Mode.NONE) {
            LOG.warn("退款失败注入已开启：{}（仅限测试环境）", configured);
        }
        this.mode = configured;
    }

    Mode mode() {
        return mode;
    }

    void setModeForTest(Mode next) {
        if (!testAllowed) {
            throw new IllegalStateException("退款失败注入只允许在 local/test 环境使用");
        }
        this.mode = next;
        this.rollbackFired.set(false);
    }

    void resetForTest() {
        if (!testAllowed) {
            throw new IllegalStateException("退款失败注入只允许在 local/test 环境使用");
        }
        this.mode = Mode.NONE;
        this.rollbackFired.set(false);
    }

    /** 阶段二入口：模拟渠道直接失败。 */
    void beforeExecution(String refundNo) {
        if (mode == Mode.CHANNEL_FAIL) {
            LOG.warn("退款 {} 命中渠道失败注入", refundNo);
            throw new RefundChannelFailure();
        }
    }

    /** 票已改成 VOID、已写作废事件之后抛普通异常，验证整单回滚。 */
    void afterTickets(String refundNo) {
        if (mode == Mode.ROLLBACK_AFTER_TICKETS) {
            failOnce(refundNo, "ROLLBACK_AFTER_TICKETS");
        }
    }

    /** 票额已回补之后抛普通异常，验证整单回滚。 */
    void afterQuota(String refundNo) {
        if (mode == Mode.ROLLBACK_AFTER_QUOTA) {
            failOnce(refundNo, "ROLLBACK_AFTER_QUOTA");
        }
    }

    private void failOnce(String refundNo, String point) {
        if (rollbackFired.compareAndSet(false, true)) {
            LOG.warn("退款 {} 命中一次性回滚注入 {}", refundNo, point);
            throw new InjectedRollback(point);
        }
    }

    /** 渠道模拟失败：由扫描器转成终态 FAILED + 订单回 PAID。 */
    static final class RefundChannelFailure extends RuntimeException {
        RefundChannelFailure() {
            super("模拟退款渠道失败");
        }
    }

    /** 写入中途注入的普通异常：整笔事务回滚，订单保持 REFUNDING 等待下次扫描。 */
    static final class InjectedRollback extends RuntimeException {
        InjectedRollback(String point) {
            super("注入回滚：" + point);
        }
    }
}
