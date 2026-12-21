package cn.edu.sunshine.ticketbooking.catalog;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class ClosureScanner {
    private static final Logger LOG=LoggerFactory.getLogger(ClosureScanner.class);
    private final ClosureService service;
    private final Environment environment;

    ClosureScanner(ClosureService service,Environment environment) {
        this.service=service;
        this.environment=environment;
    }
    @EventListener(ApplicationReadyEvent.class)
    public void ready() { scheduled(); }

    @Scheduled(fixedDelayString="${ticketing.closures.scan-interval-ms:5000}")
    public void scheduled() {
        if(environment.getProperty("ticketing.closures.scan-enabled",Boolean.class,true)) scanOnce();
    }

    public synchronized void scanOnce() {
        try {
            for(long id:service.dueClosures()) {
                try { service.finishClosure(id); }
                catch(RuntimeException error) { LOG.warn("公告 {} 自然结束事件待重试",id,error); }
            }
            for(long id:service.dueHandling()) {
                try { service.prepareHandling(id); }
                catch(RuntimeException error) {
                    LOG.warn("公告订单跟进 {} 待重试",id,error);
                    try { service.handlingFailed(id,error); }
                    catch(RuntimeException markError) { LOG.warn("跟进 {} 未能登记失败",id,markError); }
                }
            }
        } catch(RuntimeException error) { LOG.warn("公告任务扫描待重试",error); }
    }
}
