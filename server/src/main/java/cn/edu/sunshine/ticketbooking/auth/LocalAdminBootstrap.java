package cn.edu.sunshine.ticketbooking.auth;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
@Profile("local")
class LocalAdminBootstrap implements ApplicationRunner {
    private final AccountService accounts;
    private final Environment environment;

    LocalAdminBootstrap(AccountService accounts, Environment environment) {
        this.accounts = accounts;
        this.environment = environment;
    }

    @Override
    public void run(ApplicationArguments args) {
        String name = environment.getProperty("TICKET_ADMIN_USERNAME");
        String password = environment.getProperty("TICKET_ADMIN_PASSWORD");
        if (name == null && password == null) {
            return;
        }
        if (name == null || password == null) {
            throw new IllegalStateException("启动管理员时需同时配置 TICKET_ADMIN_USERNAME 与 TICKET_ADMIN_PASSWORD");
        }
        accounts.bootstrapAdmin(name, password);
    }
}
