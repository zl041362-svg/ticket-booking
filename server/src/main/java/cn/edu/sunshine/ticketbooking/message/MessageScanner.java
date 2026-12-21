package cn.edu.sunshine.ticketbooking.message;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class MessageScanner {
    private static final Logger LOG = LoggerFactory.getLogger(MessageScanner.class);
    private final MessageDelivery delivery;
    private final Environment environment;

    MessageScanner(MessageDelivery delivery, Environment environment) {
        this.delivery = delivery;
        this.environment = environment;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() { scheduledScan(); }

    @Scheduled(fixedDelayString = "${ticketing.messages.scan-interval-ms:30000}")
    public void scheduledScan() {
        if (environment.getProperty("ticketing.messages.scan-enabled", Boolean.class, true)) scanOnce();
    }

    public synchronized void scanOnce() {
        try {
            delivery.discover();
            for (long id : delivery.dueIds()) {
                try {
                    delivery.deliver(id);
                } catch (RuntimeException error) {
                    LOG.warn("消息任务 {} 投递未提交，下轮重试", id, error);
                    try {
                        delivery.failed(id, error.getClass().getSimpleName());
                    } catch (RuntimeException markError) {
                        LOG.warn("消息任务 {} 暂时无法登记失败，任务仍待处理", id, markError);
                    }
                }
            }
        } catch (RuntimeException error) {
            LOG.warn("消息扫描未完成，下轮重试", error);
        }
    }
}
