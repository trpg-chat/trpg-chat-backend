package chat.tabletop;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@Service
class Moderation {
    private final Database db;
    private final Rooms rooms;
    private final AuditLog audit;

    Moderation(Database db, Rooms rooms, AuditLog audit) {
        this.db = db;
        this.rooms = rooms;
        this.audit = audit;
    }

    @Transactional
    void user(long actor, long target, boolean banned, String reason) {
        String note = Input.required(reason, 500, "操作原因");
        var user = db.one("SELECT name,banned,platform_admin FROM users WHERE id=? FOR UPDATE", target);
        if (banned && Boolean.TRUE.equals(user.get("platformAdmin"))) throw ApiException.forbidden();
        if (Boolean.valueOf(banned).equals(user.get("banned"))) return;
        db.update("UPDATE users SET banned=? WHERE id=?", banned, target);
        if (banned) {
            db.update("DELETE FROM sessions WHERE user_id=?", target);
            db.update("DELETE FROM password_resets WHERE user_id=?", target);
            rooms.changed();
        }
        audit.record(actor, banned ? "BAN_USER" : "UNBAN_USER", "USER", target, (String) user.get("name"), note);
    }

    @Transactional
    void server(long actor, long target, boolean disabled, String reason) {
        String note = Input.required(reason, 500, "操作原因");
        var server = db.one("SELECT name,disabled FROM servers WHERE id=? FOR UPDATE", target);
        if (Boolean.valueOf(disabled).equals(server.get("disabled"))) return;
        db.update("UPDATE servers SET disabled=? WHERE id=?", disabled, target);
        if (disabled) rooms.changed();
        audit.record(actor, disabled ? "DISABLE_SERVER" : "ENABLE_SERVER", "SERVER", target, (String) server.get("name"), note);
    }

    @Transactional
    void resolve(long actor, long target, String status, String reason) {
        String next = Input.required(status, 10, "处理结果");
        if (!Set.of("RESOLVED", "DISMISSED").contains(next)) throw ApiException.invalid("无效的处理结果");
        String note = Input.required(reason, 500, "处理说明");
        var report = db.one("SELECT status FROM reports WHERE id=? FOR UPDATE", target);
        if (!"OPEN".equals(report.get("status"))) throw new ApiException(409, "举报已处理，请刷新列表");
        db.update("UPDATE reports SET status=?,resolution=? WHERE id=?", next, note, target);
        audit.record(actor, next + "_REPORT", "REPORT", target, null, note);
    }
}

@RestController
@PlatformAdmin
@RequestMapping("/api/admin")
class ModerationController {
    private static final int PAGE_SIZE = 25;
    private final Database db;
    private final Moderation moderation;

    ModerationController(Database db, Moderation moderation) {
        this.db = db;
        this.moderation = moderation;
    }

    record UserAction(Boolean banned, String reason) {}
    record ServerAction(Boolean disabled, String reason) {}
    record ReportAction(String status, String reason) {}

    private int offset(int page) {
        if (page < 0 || page > 100_000) throw ApiException.invalid("无效的页码");
        return page * PAGE_SIZE;
    }

    private String search(String value) {
        return search(value, 100);
    }

    private String search(String value, int maxLength) {
        if (value.length() > maxLength || value.indexOf(0) >= 0) throw ApiException.invalid("搜索内容过长或格式无效");
        return value.strip();
    }

    private Map<String, Object> page(List<Map<String, Object>> results) {
        return Map.of("items", results.stream().limit(PAGE_SIZE).toList(), "hasMore", results.size() > PAGE_SIZE);
    }

    @GetMapping("/users")
    Map<String, Object> users(@RequestParam(defaultValue = "") String q, @RequestParam(defaultValue = "0") int page) {
        String query = search(q);
        return page(db.rows("""
                SELECT id,email,name,platform_admin,banned,created_at FROM users
                WHERE position(lower(?) in lower(email))>0 OR position(lower(?) in lower(name))>0
                ORDER BY id DESC LIMIT ? OFFSET ?
                """, query, query, PAGE_SIZE + 1, offset(page)));
    }

    @GetMapping("/servers")
    Map<String, Object> servers(@RequestParam(defaultValue = "") String q, @RequestParam(defaultValue = "0") int page) {
        String query = search(q);
        return page(db.rows("""
                SELECT s.id,s.name,u.name AS owner_name,s.disabled,s.created_at FROM servers s
                JOIN users u ON u.id=s.owner_id
                WHERE position(lower(?) in lower(s.name))>0 OR position(lower(?) in lower(u.name))>0
                ORDER BY s.id DESC LIMIT ? OFFSET ?
                """, query, query, PAGE_SIZE + 1, offset(page)));
    }

    @GetMapping("/reports")
    Map<String, Object> reports(@RequestParam(defaultValue = "") String status, @RequestParam(defaultValue = "0") int page) {
        if (!Set.of("", "OPEN", "RESOLVED", "DISMISSED").contains(status)) throw ApiException.invalid("无效的举报状态");
        return page(db.rows("""
                SELECT r.id,r.message_id,c.name AS channel_name,s.name AS server_name,
                  reporter.name AS reporter_name,author.name AS author_name,r.body,r.reason,r.status,r.created_at,r.resolution
                FROM reports r JOIN messages m ON m.id=r.message_id JOIN channels c ON c.id=m.channel_id
                JOIN servers s ON s.id=c.server_id JOIN users reporter ON reporter.id=r.reporter_id
                JOIN users author ON author.id=m.author_id
                WHERE (?='' OR r.status=?) ORDER BY r.id DESC LIMIT ? OFFSET ?
                """, status, status, PAGE_SIZE + 1, offset(page)));
    }

    @GetMapping("/reports/{id}/context")
    List<Map<String, Object>> context(@PathVariable long id) {
        var report = db.one("""
                SELECT m.id,m.channel_id FROM reports r JOIN messages m ON m.id=r.message_id WHERE r.id=?
                """, id);
        var previous = db.rows(Messages.QUERY + " WHERE m.channel_id=? AND m.id<=? ORDER BY m.id DESC LIMIT 6",
                report.get("channelId"), report.get("id"));
        var next = db.rows(Messages.QUERY + " WHERE m.channel_id=? AND m.id>? ORDER BY m.id LIMIT 5",
                report.get("channelId"), report.get("id"));
        var context = new java.util.ArrayList<>(previous.reversed());
        context.addAll(next);
        return context;
    }

    @GetMapping("/audit")
    Map<String, Object> audit(@RequestParam(defaultValue = "") String q,
                              @RequestParam(defaultValue = "") String action,
                              @RequestParam(defaultValue = "") String account,
                              @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
                              @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime before,
                              @RequestParam(defaultValue = "0") int page) {
        String query = search(q);
        String operation = search(action);
        String accountQuery = search(account, 254);
        if (from != null && before != null && !from.isBefore(before)) {
            throw ApiException.invalid("开始时间须早于结束时间");
        }
        return page(db.rows("""
                SELECT a.id,a.actor_id,u.name AS actor_name,u.email AS actor_email,
                       a.action,a.target_type,a.target_id,a.target_name,
                       a.reason,a.created_at
                FROM audit_log a JOIN users u ON u.id=a.actor_id
                WHERE (?='' OR a.action=?)
                  AND (?='' OR position(lower(?) in lower(u.name))>0
                            OR position(lower(?) in lower(a.target_name))>0
                            OR position(lower(?) in lower(a.reason))>0)
                  AND (?='' OR position(lower(?) in lower(u.email))>0 OR a.actor_id::text=?)
                  AND a.created_at >= COALESCE(?, '-infinity'::timestamptz)
                  AND a.created_at < COALESCE(?, 'infinity'::timestamptz)
                ORDER BY a.id DESC LIMIT ? OFFSET ?
                """, operation, operation, query, query, query, query, accountQuery, accountQuery, accountQuery,
                from, before, PAGE_SIZE + 1, offset(page)));
    }

    @PatchMapping("/users/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void user(Accounts.Identity actor, @PathVariable long id, @RequestBody UserAction body) {
        if (body.banned() == null) throw ApiException.invalid("请选择账号状态");
        moderation.user(actor.id(), id, body.banned(), body.reason());
    }

    @PatchMapping("/servers/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void server(Accounts.Identity actor, @PathVariable long id, @RequestBody ServerAction body) {
        if (body.disabled() == null) throw ApiException.invalid("请选择服务器状态");
        moderation.server(actor.id(), id, body.disabled(), body.reason());
    }

    @PatchMapping("/reports/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void report(Accounts.Identity actor, @PathVariable long id, @RequestBody ReportAction body) {
        moderation.resolve(actor.id(), id, body.status(), body.reason());
    }
}
