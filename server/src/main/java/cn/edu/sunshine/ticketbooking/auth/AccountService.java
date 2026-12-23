package cn.edu.sunshine.ticketbooking.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Locale;
import java.util.regex.Pattern;

import cn.edu.sunshine.ticketbooking.api.TicketingException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class AccountService {
    private static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9_]{4,24}");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final Duration SESSION_LIFETIME = Duration.ofHours(8);
    private static final ZoneId TICKETING_ZONE = ZoneId.of("Asia/Shanghai");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcClient jdbc;
    private final Clock clock;

    AccountService(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public CheckerAccount createChecker(String username, String password) {
        String name = normalizedUsername(username);
        validatePassword(password);
        try {
            insert(name, password, Role.CHECKER);
        } catch (DuplicateKeyException exception) {
            throw TicketingException.conflict("USERNAME_TAKEN", "用户名已被使用");
        }
        long id = jdbc.sql("SELECT id FROM accounts WHERE username = :username")
                .param("username", name)
                .query(Long.class)
                .single();
        return new CheckerAccount(id, name);
    }

    Registered register(String username, String password) {
        String name = normalizedUsername(username);
        validatePassword(password);
        try {
            insert(name, password, Role.TOURIST);
        } catch (DuplicateKeyException exception) {
            throw TicketingException.conflict("USERNAME_TAKEN", "用户名已被使用");
        }
        return new Registered(name, Role.TOURIST);
    }

    Login login(String username, String password, Role required) {
        String name = normalizedUsername(username);
        if (password.length() < 6 || password.length() > 128) {
            throw TicketingException.invalid("登录密码长度为 6 至 128 个字符");
        }
        Credentials account = findCredentials(name);
        boolean correct = PasswordHashes.matches(password, account == null ? null : account.passwordHash());
        if (!correct || account.role() != required) {
            throw unauthenticated("用户名、密码或登录入口不正确");
        }

        byte[] entropy = new byte[32];
        RANDOM.nextBytes(entropy);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(entropy);
        Instant expiry = clock.instant().plus(SESSION_LIFETIME);
        jdbc.sql("""
                INSERT INTO account_sessions (token_hash, account_id, expires_at_utc)
                VALUES (:tokenHash, :accountId, :expiry)
                """)
                .param("tokenHash", digest(token))
                .param("accountId", account.id())
                .param("expiry", utc(expiry))
                .update();
        return new Login(name, required, token, expiry.atZone(TICKETING_ZONE).toOffsetDateTime());
    }

    public Principal require(String authorization, Role expected) {
        Principal principal = authenticate(bearerDigest(authorization));
        if (principal.role() != expected) {
            throw new TicketingException(HttpStatus.FORBIDDEN, "FORBIDDEN", "当前角色无权执行此操作");
        }
        return principal;
    }

    void logout(String authorization) {
        byte[] hash = bearerDigest(authorization);
        authenticate(hash);
        jdbc.sql("UPDATE account_sessions SET revoked_at_utc = :now WHERE token_hash = :hash AND revoked_at_utc IS NULL")
                .param("now", utc(clock.instant()))
                .param("hash", hash)
                .update();
    }

    void bootstrapAdmin(String username, String password, boolean demoDefaults) {
        bootstrapAccount(username, password, Role.ADMIN, "管理员", demoDefaults);
    }

    void bootstrapTourist(String username, String password, boolean demoDefaults) {
        bootstrapAccount(username, password, Role.TOURIST, "游客", demoDefaults);
    }

    private void bootstrapAccount(String username, String password, Role role, String roleLabel, boolean demoDefaults) {
        String name = normalizedUsername(username);
        String defaultDemoName = role == Role.ADMIN ? "admin" : "tourist";
        if (!demoDefaults || !name.equals(defaultDemoName) || !password.equals("123456")) {
            validatePassword(password);
        }
        Credentials existing = findCredentials(name);
        if (existing == null) {
            try {
                insert(name, password, role);
                return;
            } catch (DuplicateKeyException exception) {
                existing = findCredentials(name);
            }
        }
        if (existing == null || existing.role() != role || !PasswordHashes.matches(password, existing.passwordHash())) {
            throw new IllegalStateException(roleLabel + "启动配置与已有账号不一致，请核对本地凭据");
        }
    }

    private Principal authenticate(byte[] hash) {
        return jdbc.sql("""
                SELECT a.id, a.username, a.role
                FROM account_sessions s JOIN accounts a ON a.id = s.account_id
                WHERE s.token_hash = :hash AND s.expires_at_utc > :now AND s.revoked_at_utc IS NULL
                """)
                .param("hash", hash)
                .param("now", utc(clock.instant()))
                .query(Principal.class)
                .optional()
                .orElseThrow(() -> unauthenticated("会话无效或已过期，请重新登录"));
    }

    private void insert(String username, String password, Role role) {
        jdbc.sql("INSERT INTO accounts (username, password_hash, role) VALUES (:username, :password, :role)")
                .param("username", username)
                .param("password", PasswordHashes.hash(password))
                .param("role", role.name())
                .update();
    }

    private Credentials findCredentials(String username) {
        return jdbc.sql("SELECT id, password_hash, role FROM accounts WHERE username = :username")
                .param("username", username)
                .query(Credentials.class)
                .optional()
                .orElse(null);
    }

    public static String normalizedUsername(String username) {
        if (!USERNAME.matcher(username).matches()) {
            throw TicketingException.invalid("用户名为 4 至 24 位字母、数字或下划线");
        }
        return username.toLowerCase(Locale.ROOT);
    }

    public static void validatePassword(String password) {
        if (password.length() < 8 || password.length() > 128) {
            throw TicketingException.invalid("密码长度为 8 至 128 个字符");
        }
    }

    private static byte[] bearerDigest(String authorization) {
        if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            throw unauthenticated("请先登录");
        }
        String token = authorization.substring(7);
        if (!TOKEN.matcher(token).matches()) {
            throw unauthenticated("会话无效或已过期，请重新登录");
        }
        return digest(token);
    }

    private static byte[] digest(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("无法生成会话摘要", exception);
        }
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static TicketingException unauthenticated(String detail) {
        return new TicketingException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", detail);
    }

    public enum Role { TOURIST, ADMIN, CHECKER }
    public record Principal(long id, String username, Role role) { }
    public record CheckerAccount(long id, String username) { }
    record Registered(String username, Role role) { }
    record Login(String username, Role role, String token, OffsetDateTime expiresAt) { }
    private record Credentials(long id, String passwordHash, Role role) { }
}
