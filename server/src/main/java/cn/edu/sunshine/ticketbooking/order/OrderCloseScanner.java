package cn.edu.sunshine.ticketbooking.order;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "ticketing.close.scan-enabled", havingValue = "true", matchIfMissing = true)
class OrderCloseScanner {
    private static final Logger LOG = LoggerFactory.getLogger(OrderCloseScanner.class);
    private final OrderCloseService closes;

    OrderCloseScanner(OrderCloseService closes) {
        this.closes = closes;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        scanOnce();
    }

    @Scheduled(fixedDelayString = "${ticketing.close.scan-interval-ms:5000}")
    public void scheduledScan() {
        scanOnce();
    }

    void scanOnce() {
        for (Long id : closes.dueCandidates(100)) {
            try {
                closes.expire(id);
            } catch (RuntimeException error) {
                LOG.error("到期订单 {} 关单失败，下次扫描将重试", id, error);
            }
        }
    }
}
