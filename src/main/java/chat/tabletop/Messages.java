package chat.tabletop;

import java.util.List;
import java.util.Map;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@Service
class Messages {
    static final String QUERY = """
            SELECT m.id,m.channel_id,m.author_id,u.name AS author_name,u.avatar_url,
              m.body,m.created_at,m.edited_at,m.deleted
            FROM messages m JOIN users u ON u.id=m.author_id
            """;

    record Updated(Map<String, Object> message) {}

    private final Database db;
    private final Rooms rooms;
    private final ApplicationEventPublisher events;

    Messages(Database db, Rooms rooms, ApplicationEventPublisher events) {
        this.db = db;
        this.rooms = rooms;
        this.events = events;
    }

    @Transactional(readOnly = true)
    List<Map<String, Object>> history(long channel, long user, Long before, Long after) {
        if (before != null && after != null) throw ApiException.invalid("只能指定一个分页位置");
        rooms.channel(channel, user);
        // Resolve visibility in the same statement that retrieves history.
        String visible = """
                WHERE m.channel_id=? AND EXISTS (
                  SELECT 1 FROM channels c JOIN servers s ON s.id=c.server_id
                  JOIN members me ON me.server_id=s.id JOIN users viewer ON viewer.id=me.user_id
                  WHERE c.id=m.channel_id AND me.user_id=? AND NOT s.disabled AND NOT c.archived
                    AND NOT viewer.banned AND (NOT c.private_channel OR me.role IN ('OWNER','ADMIN'))
                )
                """;
        if (after != null) return db.rows(QUERY + visible + " AND m.id>? ORDER BY m.id LIMIT 50", channel, user, after);
        var page = before == null
                ? db.rows(QUERY + visible + " ORDER BY m.id DESC LIMIT 50", channel, user)
                : db.rows(QUERY + visible + " AND m.id<? ORDER BY m.id DESC LIMIT 50", channel, user, before);
        return page.reversed();
    }

    private void lockRoom(long channel, long user) {
        var room = rooms.channel(channel, user);
        rooms.lockServer((long) room.get("serverId"));
        db.one("SELECT id FROM users WHERE id=? AND NOT banned FOR SHARE", user);
        rooms.channel(channel, user);
    }

    @Transactional
    Map<String, Object> send(long channel, long user, String text) {
        String body = Input.required(text, 4000, "消息");
        lockRoom(channel, user);
        long id = (long) db.one("INSERT INTO messages(channel_id,author_id,body) VALUES (?,?,?) RETURNING id",
                channel, user, body).get("id");
        return publish(id);
    }

    @Transactional
    Map<String, Object> edit(long id, long user, String text, boolean delete) {
        var existing = db.one("SELECT channel_id,author_id FROM messages WHERE id=?", id);
        long channel = (long) existing.get("channelId");
        lockRoom(channel, user);
        if ((long) existing.get("authorId") != user) throw ApiException.forbidden();
        db.one("""
                UPDATE messages SET body=?,deleted=?,edited_at=clock_timestamp()
                WHERE id=? AND NOT deleted RETURNING id
                """, delete ? "" : Input.required(text, 4000, "消息"), delete, id);
        return publish(id);
    }

    private Map<String, Object> publish(long id) {
        var message = db.one(QUERY + " WHERE m.id=?", id);
        events.publishEvent(new Updated(message));
        return message;
    }

    @Transactional
    void report(long id, long reporter, String reason) {
        var existing = db.one("SELECT channel_id FROM messages WHERE id=?", id);
        long channel = (long) existing.get("channelId");
        lockRoom(channel, reporter);
        var current = db.one("SELECT author_id,body FROM messages WHERE id=? AND NOT deleted", id);
        if ((long) current.get("authorId") == reporter) throw ApiException.invalid("不能举报自己的消息");
        db.update("INSERT INTO reports(message_id,reporter_id,body,reason) VALUES (?,?,?,?)",
                id, reporter, current.get("body"), Input.required(reason, 500, "举报原因"));
    }
}

@RestController
@Profile("!realtime")
@RequestMapping("/api")
class MessagesController {
    private final Messages messages;
    private final RedisState redis;

    MessagesController(Messages messages, RedisState redis) {
        this.messages = messages;
        this.redis = redis;
    }

    record Text(String body) {}
    record Report(String reason) {}

    @GetMapping("/channels/{id}/messages")
    List<Map<String, Object>> history(Accounts.Identity actor, @PathVariable long id,
                                     @RequestParam(required = false) Long before,
                                     @RequestParam(required = false) Long after) {
        return messages.history(id, actor.id(), before, after);
    }

    @PostMapping("/channels/{id}/messages")
    Map<String, Object> send(Accounts.Identity actor, @PathVariable long id, @RequestBody Text body) {
        redis.limit("message", Long.toString(actor.id()), 40, 10);
        return messages.send(id, actor.id(), body.body());
    }

    @PatchMapping("/messages/{id}")
    Map<String, Object> edit(Accounts.Identity actor, @PathVariable long id, @RequestBody Text body) {
        redis.limit("message", Long.toString(actor.id()), 40, 10);
        return messages.edit(id, actor.id(), body.body(), false);
    }

    @DeleteMapping("/messages/{id}")
    Map<String, Object> remove(Accounts.Identity actor, @PathVariable long id) {
        redis.limit("message", Long.toString(actor.id()), 40, 10);
        return messages.edit(id, actor.id(), null, true);
    }

    @PostMapping("/messages/{id}/report")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void report(Accounts.Identity actor, @PathVariable long id, @RequestBody Report body) {
        redis.limit("report", Long.toString(actor.id()), 20, 3600);
        messages.report(id, actor.id(), body.reason());
    }
}
