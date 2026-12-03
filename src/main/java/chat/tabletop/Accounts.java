package chat.tabletop;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Service
class Accounts implements ApplicationRunner {
    static final String COOKIE = "trpg_session";
    static final String USER_FIELDS = "id, email, name, avatar_url, platform_admin, true AS personal_characters";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Duration SESSION_LIFETIME = Duration.ofDays(14);
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder(12);
    private final String dummyHash = passwords.encode("nonexistent account");
    private final Database db;
    private final AuditLog audit;
    private final ApplicationEventPublisher events;
    private final ObjectProvider<JavaMailSender> mail;
    private final String adminEmail;
    private final String adminPassword;
    private final String publicUrl;
    private final String from;
    private final boolean secureCookie;

    Accounts(Database db, AuditLog audit, ObjectProvider<JavaMailSender> mail, ApplicationEventPublisher events,
             @Value("${chat.admin-email}") String adminEmail, @Value("${chat.admin-password}") String adminPassword,
             @Value("${chat.public-url}") String publicUrl, @Value("${chat.mail-from}") String from,
             @Value("${chat.cookie-secure}") boolean secureCookie) {
        this.db = db;
        this.audit = audit;
        this.events = events;
        this.mail = mail;
        this.adminEmail = adminEmail;
        this.adminPassword = adminPassword;
        this.publicUrl = publicUrl;
        this.from = from;
        this.secureCookie = secureCookie;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (adminEmail.isBlank() && adminPassword.isBlank()) return;
        if (adminEmail.isBlank() || adminPassword.isBlank()) throw new IllegalStateException("Set both ADMIN_EMAIL and ADMIN_PASSWORD");
        String email = Input.email(adminEmail);
        db.update("""
                INSERT INTO users(email,password_hash,name,platform_admin) VALUES (?,?,?,true)
                ON CONFLICT (email) DO NOTHING
                """, email, passwords.encode(Input.password(adminPassword)), "平台管理员");
        if (!Boolean.TRUE.equals(db.one("SELECT platform_admin FROM users WHERE email=?", email).get("platformAdmin"))) {
            throw new IllegalStateException("ADMIN_EMAIL already belongs to a regular account");
        }
    }

    static String randomToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    static String sessionToken(HttpServletRequest request) {
        if (request.getCookies() != null) {
            for (Cookie cookie : request.getCookies()) {
                if (COOKIE.equals(cookie.getName())) return cookie.getValue();
            }
        }
        return null;
    }

    boolean bootstrapAdmin(String email) {
        return email != null && !adminEmail.isBlank() && email.equals(Input.email(adminEmail));
    }

    String encodePassword(String password) {
        return passwords.encode(Input.password(password));
    }

    // Callers hold the user's row lock so a concurrent login cannot survive revocation.
    void revokeSessions(long userId) {
        db.update("DELETE FROM password_resets WHERE user_id=?", userId);
        db.update("DELETE FROM sessions WHERE user_id=?", userId);
        events.publishEvent(new Rooms.AccessChanged());
    }

    record Identity(long id, boolean platformAdmin, String sessionHash) {}

    Optional<Identity> authenticate(String token) {
        if (token == null || token.length() != 43) return Optional.empty();
        return authenticateSession(hash(token));
    }

    Optional<Identity> authenticateSession(String sessionHash) {
        return db.find("""
                SELECT u.id,u.platform_admin FROM sessions s JOIN users u ON u.id=s.user_id
                WHERE s.token_hash=? AND s.expires_at>now() AND NOT u.banned
                """, sessionHash).map(user -> new Identity((long) user.get("id"), (boolean) user.get("platformAdmin"),
                sessionHash));
    }

    @Transactional
    Map<String, Object> register(String email, String password, String name, String qqNumber, HttpServletResponse response) {
        String validatedQqNumber = Input.qqNumber(qqNumber);
        String validatedEmail = email == null || email.isBlank() ? null : Input.email(email.strip());
        var user = db.find("""
                INSERT INTO users(email,password_hash,name,qq_number) VALUES (?,?,?,?)
                ON CONFLICT (qq_number) WHERE email IS NULL DO NOTHING
                RETURNING
                """ + USER_FIELDS, validatedEmail, passwords.encode(Input.password(password)),
                Input.required(name, 40, "昵称"), validatedQqNumber)
                .orElseThrow(() -> new ApiException(409, "该 QQ 号已用于登录，请直接登录或填写邮箱注册"));
        sessionCookie(response, openSession((long) user.get("id")));
        return user;
    }

    record LoginAttempt(Map<String, Object> user, String token, ApiException failure) {
        Map<String, Object> result() {
            if (failure != null) throw failure;
            return user;
        }
    }

    @Transactional
    LoginAttempt login(String identifier, boolean byQq, String password, String sourceIp) {
        // A shared QQ number may already be the only login for one legacy account.
        String condition = byQq ? """
                id = (SELECT COALESCE(MIN(id) FILTER (WHERE email IS NULL),
                                      CASE WHEN COUNT(*) = 1 THEN MIN(id) END)
                      FROM users WHERE qq_number=?)
                """ : "email=?";
        var row = db.find("SELECT " + USER_FIELDS + ", password_hash, banned FROM users WHERE " + condition + " FOR SHARE", identifier);
        String validated;
        try {
            validated = Input.password(password);
        } catch (ApiException failure) {
            row.ifPresent(user -> auditAdminSession(user, "ADMIN_LOGIN_FAILED", "密码格式无效"));
            return new LoginAttempt(null, null, failure);
        }
        String storedHash = row.map(user -> (String) user.get("passwordHash")).orElse(dummyHash);
        boolean matches = passwords.matches(validated, storedHash);
        if (!matches || row.isEmpty() || Boolean.TRUE.equals(row.get().get("banned"))) {
            row.ifPresent(user -> auditAdminSession(user, "ADMIN_LOGIN_FAILED", "凭据无效或账号已停用"));
            return new LoginAttempt(null, null, new ApiException(401, "登录账号或密码不正确，或账号已停用"));
        }
        var user = row.get();
        auditAdminSession(user, "ADMIN_LOGIN_SUCCEEDED", "");
        long userId = (long) user.get("id");
        String token = openSession(userId);
        db.update("INSERT INTO user_login_history(user_id,source_ip) VALUES (?,CAST(? AS inet))", userId, sourceIp);
        user.remove("passwordHash");
        user.remove("banned");
        return new LoginAttempt(user, token, null);
    }

    private void auditAdminSession(Map<String, Object> user, String action, String reason) {
        if (Boolean.TRUE.equals(user.get("platformAdmin"))) {
            long id = (long) user.get("id");
            audit.record(id, action, "USER", id, (String) user.get("name"), reason);
        }
    }

    void auditLimitedLogin(String email, String reason) {
        try {
            audit.recordLimitedAdminLogin(Input.email(email), reason);
        } catch (ApiException invalidEmail) {
            // An IP limit can reject the request before email validation.
        } catch (DataAccessException error) {
            LoggerFactory.getLogger(Accounts.class).warn("Could not write rate-limited login audit record");
        }
    }

    private String openSession(long user) {
        String token = randomToken();
        db.update("DELETE FROM sessions WHERE user_id=? AND expires_at<=now()", user);
        db.update("INSERT INTO sessions(token_hash,user_id,expires_at) VALUES (?,?,now()+interval '14 days')",
                hash(token), user);
        return token;
    }

    @Transactional
    void logout(String token, HttpServletResponse response) {
        if (token != null) {
            String digest = hash(token);
            // Keep the same lock order as password resets and bans.
            var user = db.find("""
                    SELECT u.id,u.name,(u.platform_admin AND NOT u.banned AND s.expires_at>now()) AS platform_admin
                    FROM sessions s JOIN users u ON u.id=s.user_id
                    WHERE s.token_hash=? FOR SHARE OF u
                    """, digest);
            if (user.isPresent() && db.update("DELETE FROM sessions WHERE token_hash=?", digest) > 0) {
                auditAdminSession(user.get(), "ADMIN_LOGOUT", "");
                events.publishEvent(new Rooms.AccessChanged());
            }
        }
        clearSessionCookie(response);
    }

    void clearSessionCookie(HttpServletResponse response) {
        cookie(response, "", Duration.ZERO);
    }

    void sessionCookie(HttpServletResponse response, String token) {
        cookie(response, token, SESSION_LIFETIME);
    }

    private void cookie(HttpServletResponse response, String value, Duration age) {
        response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(COOKIE, value).httpOnly(true)
                .secure(secureCookie).sameSite("Strict").path("/").maxAge(age).build().toString());
    }

    void sendReset(String email) {
        JavaMailSender sender = mail.getIfAvailable();
        if (sender == null) throw new ApiException(503, "密码重置邮件服务尚未配置");
        String token = randomToken();
        int issued = db.update("""
                INSERT INTO password_resets(token_hash,user_id,expires_at)
                SELECT ?,id,now()+interval '30 minutes'
                FROM (SELECT id FROM users WHERE email=? AND NOT banned FOR SHARE) AS account
                ON CONFLICT (user_id) DO UPDATE SET token_hash=EXCLUDED.token_hash,expires_at=EXCLUDED.expires_at
                """, hash(token), email);
        if (issued > 0) {
            var message = new SimpleMailMessage();
            message.setFrom(from);
            message.setTo(email);
            message.setSubject("重置 TRPG Chat 密码");
            message.setText("请在 30 分钟内打开以下链接重置密码：\n" + publicUrl.replaceAll("/+$", "") + "/?reset=" + token);
            try {
                sender.send(message);
            } catch (MailException error) {
                LoggerFactory.getLogger(Accounts.class).warn("Password reset email could not be delivered");
            }
        }
    }

    @Transactional
    void reset(String token, String password) {
        String validated = Input.password(password);
        String digest = hash(Input.required(token, 100, "重置链接"));
        var reset = db.find("SELECT user_id FROM password_resets WHERE token_hash=? AND expires_at>now()", digest)
                .orElseThrow(() -> ApiException.invalid("重置链接已失效"));
        long userId = (long) reset.get("userId");
        db.one("SELECT id FROM users WHERE id=? FOR UPDATE", userId);
        if (db.update("DELETE FROM password_resets WHERE token_hash=? AND expires_at>now()", digest) == 0) {
            throw ApiException.invalid("重置链接已失效");
        }
        db.update("UPDATE users SET password_hash=? WHERE id=?", passwords.encode(validated), userId);
        revokeSessions(userId);
    }

    @Transactional
    void changePassword(Identity identity, String currentPassword, String newPassword) {
        String validated = Input.password(newPassword);
        String current;
        try {
            current = Input.password(currentPassword);
        } catch (ApiException invalidCurrent) {
            throw ApiException.invalid("当前密码不正确");
        }

        long id = identity.id();
        var user = db.one("SELECT password_hash FROM users WHERE id=? FOR UPDATE", id);
        if (authenticateSession(identity.sessionHash()).isEmpty()) {
            throw new ApiException(401, "请先登录");
        }
        if (!passwords.matches(current, (String) user.get("passwordHash"))) {
            throw ApiException.invalid("当前密码不正确");
        }
        if (current.equals(validated)) throw ApiException.invalid("新密码须与当前密码不同");

        db.update("UPDATE users SET password_hash=? WHERE id=?", passwords.encode(validated), id);
        revokeSessions(id);
    }
}

@RestController
@RequestMapping("/api/auth")
class AuthController {
    private final Accounts accounts;
    private final Database db;
    private final RedisState redis;
    private final LoginSourceIp loginSourceIp;

    AuthController(Accounts accounts, Database db, RedisState redis, LoginSourceIp loginSourceIp) {
        this.accounts = accounts;
        this.db = db;
        this.redis = redis;
        this.loginSourceIp = loginSourceIp;
    }

    record Registration(String email, String password, String name, String qqNumber) {}
    record Credentials(String email, String qqNumber, String password) {}
    record Profile(String name, String avatarUrl) {}
    record PasswordChange(String currentPassword, String newPassword) {}
    record Email(String email) {}
    record Reset(String token, String password) {}

    @PostMapping("/register")
    Map<String, Object> register(@RequestBody Registration body, HttpServletRequest request, HttpServletResponse response) {
        redis.limit("register", request.getRemoteAddr(), 12, 3600);
        return accounts.register(body.email(), body.password(), body.name(), body.qqNumber(), response);
    }

    @PostMapping("/login")
    Map<String, Object> login(@RequestBody Credentials body, HttpServletRequest request, HttpServletResponse response) {
        boolean byQq = body.qqNumber() != null;
        if (redis.rateLimited("login-ip", request.getRemoteAddr(), 30, 300)) {
            if (!byQq) accounts.auditLimitedLogin(body.email(), "IP 登录频率超过限制");
            throw ApiException.rateLimited();
        }
        String identifier = byQq ? Input.qqNumber(body.qqNumber()) : Input.email(body.email());
        if (redis.rateLimited(byQq ? "login-qq" : "login-email", identifier, 12, 300)) {
            if (!byQq) accounts.auditLimitedLogin(identifier, "账号登录频率超过限制");
            throw ApiException.rateLimited();
        }
        // Reply after the session and its login audit commit.
        var attempt = accounts.login(identifier, byQq, body.password(), loginSourceIp.get(request));
        var user = attempt.result();
        accounts.sessionCookie(response, attempt.token());
        return user;
    }

    @PostMapping("/logout")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    void logout(HttpServletRequest request, HttpServletResponse response) {
        accounts.logout(Accounts.sessionToken(request), response);
    }

    @GetMapping("/me")
    Map<String, Object> me(Accounts.Identity identity) {
        return db.one("SELECT " + Accounts.USER_FIELDS + " FROM users WHERE id=?", identity.id());
    }

    @PatchMapping("/profile")
    Map<String, Object> profile(Accounts.Identity identity, @RequestBody Profile body) {
        return db.one("UPDATE users SET name=?, avatar_url=? WHERE id=? RETURNING " + Accounts.USER_FIELDS,
                Input.required(body.name(), 40, "昵称"), Input.imageUrl(body.avatarUrl()), identity.id());
    }

    @PatchMapping("/password")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    void changePassword(Accounts.Identity identity, @RequestBody PasswordChange body, HttpServletResponse response) {
        redis.limit("change-password", Long.toString(identity.id()), 8, 300);
        accounts.changePassword(identity, body.currentPassword(), body.newPassword());
        accounts.clearSessionCookie(response);
    }

    @PostMapping("/forgot")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    void forgot(@RequestBody Email body, HttpServletRequest request) {
        String email = Input.email(body.email());
        redis.limit("reset-ip", request.getRemoteAddr(), 15, 3600);
        redis.limit("reset-email", email, 3, 3600);
        accounts.sendReset(email);
    }

    @PostMapping("/reset")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    void reset(@RequestBody Reset body, HttpServletRequest request) {
        redis.limit("reset-submit", request.getRemoteAddr(), 20, 600);
        accounts.reset(body.token(), body.password());
    }
}
