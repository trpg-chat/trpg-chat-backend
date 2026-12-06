package chat.tabletop;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
class Announcements {
    private static final String FIELDS = "id,title,body,release_version,published_at,expires_at,withdrawn_at";
    private static final String ACTIVE = "withdrawn_at IS NULL AND expires_at > now()";
    private static final Pattern VERSION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._+-]{0,63}");
    private final Database db;
    private final AuditLog audit;
    private final ApplicationEventPublisher events;

    Announcements(Database db, AuditLog audit, ApplicationEventPublisher events) {
        this.db = db;
        this.audit = audit;
        this.events = events;
    }

    record Changed() {}

    record Draft(String title, String body, Integer durationHours, String releaseVersion) {}

    @GetMapping("/announcements/current")
    List<Map<String, Object>> current() {
        return db.rows("SELECT " + FIELDS + " FROM platform_announcements WHERE " + ACTIVE
                + " ORDER BY id DESC LIMIT 20");
    }

    @GetMapping("/announcements/deployment-ready")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deploymentReady(@RequestParam String version) {
        // The gate only exposes whether an announcement visible to clients is ready.
        db.one("""
                SELECT id FROM (
                    SELECT id,release_version,published_at,expires_at FROM platform_announcements
                    WHERE withdrawn_at IS NULL AND expires_at > now() ORDER BY id DESC LIMIT 20
                ) visible WHERE release_version=? AND published_at <= now()-interval '1 minute'
                    AND expires_at >= now()+interval '15 minutes' LIMIT 1
                """, releaseVersion(version));
    }

    @GetMapping("/admin/announcements")
    @PlatformAdmin
    List<Map<String, Object>> history() {
        return db.rows("SELECT " + FIELDS + " FROM platform_announcements ORDER BY id DESC LIMIT 50");
    }

    @PostMapping("/admin/announcements")
    @PlatformAdmin
    @Transactional
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> publish(Accounts.Identity actor, @RequestBody Draft draft) {
        int hours = draft.durationHours() == null ? 0 : draft.durationHours();
        if (hours < 1 || hours > 168) throw ApiException.invalid("显示时长须为 1 到 168 小时");
        String title = Input.required(draft.title(), 100, "公告标题");
        var announcement = db.one("""
                INSERT INTO platform_announcements(actor_id,title,body,release_version,expires_at)
                VALUES (?,?,?,?,now()+make_interval(hours => ?)) RETURNING
                """ + FIELDS, actor.id(), title,
                Input.required(draft.body(), 2000, "公告正文"), releaseVersion(draft.releaseVersion()), hours);
        audit.record(actor.id(), "PUBLISH_ANNOUNCEMENT", "ANNOUNCEMENT", (long) announcement.get("id"), title, "");
        events.publishEvent(new Changed());
        return announcement;
    }

    @DeleteMapping("/admin/announcements/{id}")
    @PlatformAdmin
    @Transactional
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void withdraw(Accounts.Identity actor, @PathVariable long id) {
        db.find("""
                UPDATE platform_announcements SET withdrawn_at=now()
                WHERE id=? AND withdrawn_at IS NULL RETURNING title
                """, id).ifPresent(announcement -> {
            audit.record(actor.id(), "WITHDRAW_ANNOUNCEMENT", "ANNOUNCEMENT", id, (String) announcement.get("title"), "");
            events.publishEvent(new Changed());
        });
    }

    private static String releaseVersion(String value) {
        if (value == null || value.isBlank()) return null;
        String version = value.strip();
        if (!VERSION.matcher(version).matches()) throw ApiException.invalid("版本号格式不正确");
        return version;
    }
}
