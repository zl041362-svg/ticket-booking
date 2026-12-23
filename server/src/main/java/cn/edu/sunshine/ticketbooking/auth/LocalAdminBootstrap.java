package cn.edu.sunshine.ticketbooking.auth;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

@Component
@Profile("local")
@Order(0)
class LocalAdminBootstrap implements ApplicationRunner {
    private final AccountService accounts;
    private final Environment environment;

    LocalAdminBootstrap(AccountService accounts, Environment environment) {
        this.accounts = accounts;
        this.environment = environment;
    }

    @Override
    public void run(ApplicationArguments args) {
        boolean demoDefaults = environment.getProperty("TICKET_DEMO_ACCOUNTS", Boolean.class, false);
        String name = environment.getProperty("TICKET_ADMIN_USERNAME");
        String password = environment.getProperty("TICKET_ADMIN_PASSWORD");
        if (name != null || password != null) {
            if (name == null || password == null) {
                throw new IllegalStateException("启动管理员时需同时配置 TICKET_ADMIN_USERNAME 与 TICKET_ADMIN_PASSWORD");
            }
            accounts.bootstrapAdmin(name, password, demoDefaults);
        }

        String touristName = environment.getProperty("TICKET_DEMO_TOURIST_USERNAME");
        String touristPassword = environment.getProperty("TICKET_DEMO_TOURIST_PASSWORD");
        if (touristName != null || touristPassword != null) {
            if (touristName == null || touristPassword == null) {
                throw new IllegalStateException("启动演示游客时需同时配置 TICKET_DEMO_TOURIST_USERNAME 与 TICKET_DEMO_TOURIST_PASSWORD");
            }
            accounts.bootstrapTourist(touristName, touristPassword, demoDefaults);
        }
    }
}
