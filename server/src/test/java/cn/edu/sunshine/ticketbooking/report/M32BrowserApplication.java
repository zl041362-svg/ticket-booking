package cn.edu.sunshine.ticketbooking.report;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import cn.edu.sunshine.ticketbooking.TicketBookingApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/** Loopback-only test server for the fixed M3.1 cross-day fixture. */
public final class M32BrowserApplication {
    private M32BrowserApplication() { }

    public static void main(String[] args) {
        new SpringApplicationBuilder(TicketBookingApplication.class, FixtureClock.class).profiles("local").run(
                "--server.address=127.0.0.1", "--server.port=18082",
                "--spring.datasource.url=jdbc:mysql://127.0.0.1:3306/ticket_booking_m31",
                "--ticketing.close.scan-enabled=false", "--ticketing.refund.scan-enabled=false",
                "--TICKET_ADMIN_USERNAME=m31_it_admin", "--TICKET_ADMIN_PASSWORD=Integration-only-M31-Admin-42");
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FixtureClock {
        @Bean
        @Primary
        Clock m32BrowserClock() {
            return Clock.fixed(Instant.parse("2026-12-21T16:00:01Z"), ZoneOffset.UTC);
        }
    }
}
