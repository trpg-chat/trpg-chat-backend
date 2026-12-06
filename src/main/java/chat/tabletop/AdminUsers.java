package chat.tabletop;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Service
class AdminUsers {
    private static final String FIELDS = "id,email,name,qq_number,avatar_url,platform_admin,banned,created_at";
    private static final int PAGE_SIZE = 25;
    private final Database db;
    private final Accounts accounts;
    private final AuditLog audit;

    AdminUsers(Database db, Accounts accounts, AuditLog audit) {
        this.db = db;
        this.accounts = accounts;
        this.audit = audit;
    }

    Map<String, Object> list(String q, String status, int page) {
        if (q.length() > 254 || q.indexOf(0) >= 0) throw ApiException.invalid("搜索内容过长或格式无效");
        if (!Set.of("", "ACTIVE", "BANNED", "ADMIN").contains(status)) throw ApiException.invalid("无效的账号状态");
        if (page < 0 || page > 100_000) throw ApiException.invalid("无效的页码");
        String query = q.strip();
        var results = db.rows("SELECT " + FIELDS + """
                 FROM users
                WHERE (?='' OR id::text=? OR position(lower(?) in lower(email))>0
                  OR position(lower(?) in lower(name))>0 OR position(? in qq_number)>0)
                AND CASE ? WHEN 'ACTIVE' THEN NOT banned WHEN 'BANNED' THEN banned
                  WHEN 'ADMIN' THEN platform_admin ELSE true END
                ORDER BY id DESC LIMIT ? OFFSET ?
                """, query, query, query, query, query, status, PAGE_SIZE + 1, page * PAGE_SIZE);
        return Map.of("items", results.stream().limit(PAGE_SIZE).toList(), "hasMore", results.size() > PAGE_SIZE);
    }

    Map<String, Object> detail(long id) {
        var user = db.one("SELECT " + FIELDS + """
                 ,(SELECT count(*) FROM sessions WHERE user_id=users.id AND expires_at>now()) AS active_sessions
                 FROM users WHERE id=?
                """, id);
        user.put("bootstrapAdmin", accounts.bootstrapAdmin((String) user.get("email")));
        return user;
    }

    @Transactional(readOnly = true)
    Map<String, Object> loginHistory(long id, int page) {
        if (page < 0 || page > 100_000) throw ApiException.invalid("无效的页码");
        db.one("SELECT id FROM users WHERE id=?", id);
        var rows = db.rows("""
                SELECT id,logged_in_at,host(source_ip) AS source_ip
                FROM user_login_history WHERE user_id=?
                ORDER BY logged_in_at DESC,id DESC LIMIT ? OFFSET ?
                """, id, PAGE_SIZE + 1, page * PAGE_SIZE);
        return Map.of("items", rows.stream().limit(PAGE_SIZE).toList(), "hasMore", rows.size() > PAGE_SIZE);
    }

    private record Profile(String email, String qqNumber, String name, String avatarUrl) {
        static Profile validated(String email, String qqNumber, String name, String avatarUrl) {
            String loginEmail = email == null || email.isBlank() ? null : Input.email(email);
            String qq = loginEmail != null && (qqNumber == null || qqNumber.isBlank()) ? null : Input.qqNumber(qqNumber);
            return new Profile(loginEmail, qq, Input.required(name, 40, "昵称"), Input.imageUrl(avatarUrl));
        }
    }

    @Transactional
    Map<String, Object> create(Accounts.Identity actor, String email, String qqNumber, String name, String avatarUrl,
                               String password, String reason) {
        Profile profile = Profile.validated(email, qqNumber, name, avatarUrl);
        String note = Input.required(reason, 500, "操作原因");
        String hash = accounts.encodePassword(password);
        lockTarget(actor, actor.id());
        long id;
        try {
            id = (long) db.one("""
                    INSERT INTO users(email,qq_number,name,avatar_url,password_hash) VALUES (?,?,?,?,?)
                    RETURNING id
                    """, profile.email(), profile.qqNumber(), profile.name(), profile.avatarUrl(), hash).get("id");
        } catch (DuplicateKeyException conflict) {
            throw loginConflict();
        }
        audit.record(actor.id(), "CREATE_USER", "USER", id, profile.name(), note);
        return detail(id);
    }

    @Transactional
    void profile(Accounts.Identity actor, long target, String email, String qqNumber, String name, String avatarUrl, String reason) {
        Profile profile = Profile.validated(email, qqNumber, name, avatarUrl);
        String note = Input.required(reason, 500, "操作原因");
        var user = lockTarget(actor, target);
        String previousEmail = (String) user.get("email");
        boolean emailChanged = !Objects.equals(previousEmail, profile.email());
        boolean qqChanged = !Objects.equals(user.get("qqNumber"), profile.qqNumber());
        if (emailChanged && accounts.bootstrapAdmin(previousEmail)) {
            throw new ApiException(403, "初始化管理员的登录邮箱不能更改");
        }
        if (profile.email() == null && Boolean.TRUE.equals(user.get("platformAdmin"))) {
            throw ApiException.invalid("平台管理员必须保留登录邮箱");
        }
        if (!emailChanged && !qqChanged && profile.name().equals(user.get("name"))
                && Objects.equals(profile.avatarUrl(), user.get("avatarUrl"))) return;
        try {
            db.update("UPDATE users SET email=?,qq_number=?,name=?,avatar_url=? WHERE id=?",
                    profile.email(), profile.qqNumber(), profile.name(), profile.avatarUrl(), target);
        } catch (DuplicateKeyException conflict) {
            throw loginConflict();
        }
        if (emailChanged || (previousEmail == null && qqChanged)) accounts.revokeSessions(target);
        audit.record(actor.id(), "UPDATE_USER_PROFILE", "USER", target, profile.name(), note);
    }

    @Transactional
    void password(Accounts.Identity actor, long target, String password, String reason) {
        String note = Input.required(reason, 500, "操作原因");
        String hash = accounts.encodePassword(password);
        var user = lockTarget(actor, target);
        requireCredentialAccess(actor, target, user);
        db.update("UPDATE users SET password_hash=? WHERE id=?", hash, target);
        accounts.revokeSessions(target);
        record(actor, target, user, "RESET_USER_PASSWORD", note);
    }

    @Transactional
    void role(Accounts.Identity actor, long target, boolean platformAdmin, String reason) {
        String note = Input.required(reason, 500, "操作原因");
        var user = lockTarget(actor, target);
        if (Boolean.valueOf(platformAdmin).equals(user.get("platformAdmin"))) return;
        if (!platformAdmin && (actor.id() == target || accounts.bootstrapAdmin((String) user.get("email")))) {
            throw new ApiException(403, "不能撤销自己的平台管理员权限或初始化管理员权限");
        }
        if (platformAdmin && (Boolean.TRUE.equals(user.get("banned")) || user.get("email") == null)) {
            throw ApiException.invalid("仅可向有登录邮箱且未封禁的账号授予平台管理员权限");
        }
        db.update("UPDATE users SET platform_admin=? WHERE id=?", platformAdmin, target);
        accounts.revokeSessions(target);
        record(actor, target, user, platformAdmin ? "GRANT_PLATFORM_ADMIN" : "REVOKE_PLATFORM_ADMIN", note);
    }

    @Transactional
    void revokeSessions(Accounts.Identity actor, long target, String reason) {
        String note = Input.required(reason, 500, "操作原因");
        var user = lockTarget(actor, target);
        requireCredentialAccess(actor, target, user);
        accounts.revokeSessions(target);
        record(actor, target, user, "REVOKE_USER_SESSIONS", note);
    }

    @Transactional
    void ban(Accounts.Identity actor, long target, boolean banned, String reason) {
        String note = Input.required(reason, 500, "操作原因");
        var user = lockTarget(actor, target);
        if (banned && Boolean.TRUE.equals(user.get("platformAdmin"))) {
            throw new ApiException(403, "请先撤销该账号的平台管理员权限");
        }
        if (Boolean.valueOf(banned).equals(user.get("banned"))) return;
        db.update("UPDATE users SET banned=? WHERE id=?", banned, target);
        if (banned) accounts.revokeSessions(target);
        record(actor, target, user, banned ? "BAN_USER" : "UNBAN_USER", note);
    }

    private Map<String, Object> lockTarget(Accounts.Identity actor, long target) {
        // Consistent lock order when two administrators act on each other.
        var users = db.rows("SELECT " + FIELDS + " FROM users WHERE id IN (?,?) ORDER BY id FOR UPDATE", actor.id(), target);
        var current = accounts.authenticateSession(actor.sessionHash())
                .orElseThrow(() -> new ApiException(401, "请先登录"));
        if (!current.platformAdmin()) throw ApiException.forbidden();
        return users.stream().filter(user -> (long) user.get("id") == target).findFirst().orElseThrow(ApiException::missing);
    }

    private void requireCredentialAccess(Accounts.Identity actor, long target, Map<String, Object> user) {
        if (actor.id() != target && accounts.bootstrapAdmin((String) user.get("email"))) {
            throw new ApiException(403, "仅初始化管理员本人可以重置自己的密码或撤销会话");
        }
    }

    private void record(Accounts.Identity actor, long target, Map<String, Object> user, String action, String reason) {
        audit.record(actor.id(), action, "USER", target, (String) user.get("name"), reason);
    }

    private static ApiException loginConflict() {
        return new ApiException(409, "该登录邮箱或 QQ 号已被使用");
    }
}

@RestController
@PlatformAdmin
@RequestMapping("/api/admin/users")
class AdminUsersController {
    private final AdminUsers users;

    AdminUsersController(AdminUsers users) {
        this.users = users;
    }

    record Create(String email, String qqNumber, String name, String avatarUrl, String password, String reason) {}
    record Profile(String email, String qqNumber, String name, String avatarUrl, String reason) {}
    record Password(String password, String reason) {}
    record Role(Boolean platformAdmin, String reason) {}
    record Reason(String reason) {}
    record Ban(Boolean banned, String reason) {}

    @GetMapping
    Map<String, Object> list(@RequestParam(defaultValue = "") String q, @RequestParam(defaultValue = "") String status,
                             @RequestParam(defaultValue = "0") int page) {
        return users.list(q, status, page);
    }

    @GetMapping("/{id}")
    Map<String, Object> detail(@PathVariable long id) {
        return users.detail(id);
    }

    @GetMapping("/{id}/login-history")
    Map<String, Object> loginHistory(@PathVariable long id, @RequestParam(defaultValue = "0") int page) {
        return users.loginHistory(id, page);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> create(Accounts.Identity actor, @RequestBody Create body) {
        return users.create(actor, body.email(), body.qqNumber(), body.name(), body.avatarUrl(),
                body.password(), body.reason());
    }

    @PatchMapping("/{id}/profile")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void profile(Accounts.Identity actor, @PathVariable long id, @RequestBody Profile body) {
        users.profile(actor, id, body.email(), body.qqNumber(), body.name(), body.avatarUrl(), body.reason());
    }

    @PutMapping("/{id}/password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void password(Accounts.Identity actor, @PathVariable long id, @RequestBody Password body) {
        users.password(actor, id, body.password(), body.reason());
    }

    @PatchMapping("/{id}/role")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void role(Accounts.Identity actor, @PathVariable long id, @RequestBody Role body) {
        if (body.platformAdmin() == null) throw ApiException.invalid("请选择平台角色");
        users.role(actor, id, body.platformAdmin(), body.reason());
    }

    @PostMapping("/{id}/revoke-sessions")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void revokeSessions(Accounts.Identity actor, @PathVariable long id, @RequestBody Reason body) {
        users.revokeSessions(actor, id, body.reason());
    }

    @PatchMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void ban(Accounts.Identity actor, @PathVariable long id, @RequestBody Ban body) {
        if (body.banned() == null) throw ApiException.invalid("请选择账号状态");
        users.ban(actor, id, body.banned(), body.reason());
    }
}
