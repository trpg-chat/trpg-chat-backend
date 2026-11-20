package chat.tabletop;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@Service
class Rooms {
    record AccessChanged() {}
    static final String SERVER = "s.id,s.name,s.icon_url,m.role";
    static final String CHANNEL = "id,name,category_id,position,private_channel";

    private final Database db;
    private final ApplicationEventPublisher events;

    Rooms(Database db, ApplicationEventPublisher events) {
        this.db = db;
        this.events = events;
    }

    Map<String, Object> membership(long server, long user) {
        return db.one("SELECT " + SERVER + """
                 FROM servers s JOIN members m ON m.server_id=s.id JOIN users u ON u.id=m.user_id
                 WHERE s.id=? AND m.user_id=? AND NOT s.disabled AND NOT u.banned
                """, server, user);
    }

    Map<String, Object> channel(long id, long user) {
        return db.one("""
                SELECT c.id,c.server_id,c.category_id,c.private_channel,m.role FROM channels c
                JOIN servers s ON s.id=c.server_id JOIN members m ON m.server_id=s.id
                JOIN users u ON u.id=m.user_id
                WHERE c.id=? AND m.user_id=? AND NOT s.disabled AND NOT c.archived AND NOT u.banned
                  AND (NOT c.private_channel OR m.role IN ('ADMIN','OWNER'))
                """, id, user);
    }

    void manager(long server, long user) {
        if ("MEMBER".equals(membership(server, user).get("role"))) throw ApiException.forbidden();
    }

    void lockServer(long id) {
        db.one("SELECT id FROM servers WHERE id=? FOR UPDATE", id);
    }

    void changed() {
        events.publishEvent(new AccessChanged());
    }

    @Transactional
    Map<String, Object> create(long actor, String name, String icon) {
        long id = (long) db.one("INSERT INTO servers(name,icon_url,owner_id) VALUES (?,?,?) RETURNING id",
                Input.required(name, 60, "服务器名称"), Input.imageUrl(icon), actor).get("id");
        db.update("INSERT INTO members(server_id,user_id,role) VALUES (?,?,'OWNER')", id, actor);
        db.update("INSERT INTO channels(server_id,name,position) VALUES (?, '大厅', 0)", id);
        return membership(id, actor);
    }

    @Transactional
    Map<String, Object> edit(long server, long actor, String name, String icon) {
        lockServer(server);
        manager(server, actor);
        db.update("UPDATE servers SET name=?,icon_url=? WHERE id=?",
                Input.required(name, 60, "服务器名称"), Input.imageUrl(icon), server);
        return membership(server, actor);
    }

    @Transactional
    Map<String, Object> category(long server, long actor, String name) {
        lockServer(server);
        manager(server, actor);
        return db.one("""
                INSERT INTO categories(server_id,name,position)
                SELECT ?,?,COALESCE(MAX(position)+1,0) FROM categories WHERE server_id=?
                RETURNING id,name,position
                """, server, Input.required(name, 60, "分类名称"), server);
    }

    @Transactional
    Map<String, Object> editCategory(long id, long actor, String name, Integer position) {
        long server = categoryServer(id);
        lockServer(server);
        manager(server, actor);
        db.update("UPDATE categories SET name=? WHERE id=?", Input.required(name, 60, "分类名称"), id);
        if (position != null) reorder("categories", "server_id=?", id, position, server);
        return db.one("SELECT id,name,position FROM categories WHERE id=?", id);
    }

    @Transactional
    void removeCategory(long id, long actor) {
        long server = categoryServer(id);
        lockServer(server);
        manager(server, actor);
        db.update("""
                WITH moved AS (
                  SELECT id, row_number() OVER (ORDER BY position,id) AS n FROM channels WHERE category_id=?
                ), root AS (
                  SELECT COALESCE(MAX(position),-1) AS last FROM channels WHERE server_id=? AND category_id IS NULL
                )
                UPDATE channels SET category_id=NULL,position=(root.last+moved.n)::integer
                FROM moved,root WHERE channels.id=moved.id
                """, id, server);
        db.update("DELETE FROM categories WHERE id=?", id);
    }

    private long categoryServer(long id) {
        return (long) db.one("SELECT server_id FROM categories WHERE id=?", id).get("serverId");
    }

    private void validateCategory(long server, Long category) {
        if (category != null) db.one("SELECT id FROM categories WHERE id=? AND server_id=?", category, server);
    }

    @Transactional
    Map<String, Object> createChannel(long server, long actor, String name, Long category, boolean restricted) {
        lockServer(server);
        manager(server, actor);
        validateCategory(server, category);
        return db.one("""
                INSERT INTO channels(server_id,category_id,name,private_channel,position)
                SELECT ?,?,?,?,COALESCE(MAX(position)+1,0) FROM channels
                WHERE server_id=? AND category_id IS NOT DISTINCT FROM CAST(? AS bigint) AND NOT archived
                RETURNING
                """ + CHANNEL, server, category, Input.required(name, 60, "频道名称"), restricted, server, category);
    }

    @Transactional
    Map<String, Object> editChannel(long id, long actor, String name, Long category, Integer position, boolean restricted) {
        long server = channelServer(id);
        lockServer(server);
        manager(server, actor);
        validateCategory(server, category);
        db.one("""
                UPDATE channels SET name=?,private_channel=?,
                  position=CASE WHEN category_id IS DISTINCT FROM CAST(? AS bigint) THEN
                  (SELECT COALESCE(MAX(position)+1,0) FROM channels WHERE server_id=?
                    AND category_id IS NOT DISTINCT FROM CAST(? AS bigint) AND NOT archived)
                  ELSE position END,category_id=? WHERE id=? AND NOT archived RETURNING id
                """, Input.required(name, 60, "频道名称"), restricted, category, server, category, category, id);
        if (position != null) {
            reorder("channels", "server_id=? AND category_id IS NOT DISTINCT FROM CAST(? AS bigint) AND NOT archived",
                    id, position, server, category);
        }
        changed();
        return db.one("SELECT " + CHANNEL + " FROM channels WHERE id=?", id);
    }

    private void reorder(String table, String scope, long id, int position, Object... scopeArgs) {
        var ids = new java.util.ArrayList<>(db.rows("SELECT id FROM " + table + " WHERE " + scope
                + " ORDER BY position,id", scopeArgs).stream().map(row -> (long) row.get("id")).toList());
        if (!ids.remove(id)) throw ApiException.missing();
        ids.add(Math.clamp(position, 0, ids.size()), id);
        for (int i = 0; i < ids.size(); i++) db.update("UPDATE " + table + " SET position=? WHERE id=? AND position<>?",
                i, ids.get(i), i);
    }

    @Transactional
    void removeChannel(long id, long actor) {
        long server = channelServer(id);
        lockServer(server);
        manager(server, actor);
        db.update("UPDATE channels SET archived=true WHERE id=?", id);
        changed();
    }

    private long channelServer(long id) {
        return (long) db.one("SELECT server_id FROM channels WHERE id=? AND NOT archived", id).get("serverId");
    }

    @Transactional
    Map<String, Object> invite(long server, long actor, int hours) {
        if (hours < 1 || hours > 168) throw ApiException.invalid("邀请有效期须为 1 至 168 小时");
        lockServer(server);
        manager(server, actor);
        return db.one("""
                INSERT INTO invites(code,server_id,expires_at)
                VALUES (?,?,now()+(? * interval '1 hour')) RETURNING code,expires_at
                """, Accounts.randomToken(), server, hours);
    }

    @Transactional
    void revoke(long server, long actor, String code) {
        lockServer(server);
        manager(server, actor);
        db.update("DELETE FROM invites WHERE server_id=? AND code=?", server, code);
    }

    @Transactional
    Map<String, Object> join(String code, long user) {
        var invite = db.find("SELECT server_id FROM invites WHERE code=? AND expires_at>now()", code)
                .orElseThrow(() -> new ApiException(404, "邀请不存在或已失效"));
        long server = (long) invite.get("serverId");
        lockServer(server);
        db.find("""
                SELECT i.code FROM invites i JOIN servers s ON s.id=i.server_id
                WHERE i.code=? AND i.expires_at>now() AND NOT s.disabled
                """, code).orElseThrow(() -> new ApiException(404, "邀请不存在或已失效"));
        if (db.update("INSERT INTO members(server_id,user_id,role) VALUES (?,?,'MEMBER') ON CONFLICT DO NOTHING",
                server, user) > 0) changed();
        return membership(server, user);
    }

    @Transactional
    void member(long server, long actor, long target, String role) {
        lockServer(server);
        String actorRole = (String) membership(server, actor).get("role");
        String targetRole = (String) db.one("SELECT role FROM members WHERE server_id=? AND user_id=?", server, target).get("role");
        if ("OWNER".equals(targetRole)) {
            throw ApiException.invalid("服主不能退出或被移除");
        }
        if (role == null) {
            if (actor != target && !"OWNER".equals(actorRole)
                    && !("ADMIN".equals(actorRole) && "MEMBER".equals(targetRole))) throw ApiException.forbidden();
            db.update("DELETE FROM members WHERE server_id=? AND user_id=?", server, target);
        } else {
            if (!"OWNER".equals(actorRole)) throw ApiException.forbidden();
            if (!Set.of("MEMBER", "ADMIN").contains(role)) throw ApiException.invalid("无效的成员角色");
            db.update("UPDATE members SET role=? WHERE server_id=? AND user_id=?", role, server, target);
        }
        changed();
    }
}

@RestController
@RequestMapping("/api")
class RoomsController {
    private static final String READ_POSITIONS = """
            LEFT JOIN channel_reads reading ON reading.channel_id=c.id AND reading.user_id=me.user_id
            LEFT JOIN LATERAL (
              SELECT message.id FROM messages message
              WHERE message.channel_id=c.id AND message.id>COALESCE(reading.last_read_message_id,0)
                AND message.author_id<>me.user_id AND NOT message.deleted
              ORDER BY message.id LIMIT 1
            ) unread ON true
            """;

    private final Database db;
    private final Rooms rooms;
    private final RedisState redis;

    RoomsController(Database db, Rooms rooms, RedisState redis) {
        this.db = db;
        this.rooms = rooms;
        this.redis = redis;
    }

    record ServerInput(String name, String iconUrl) {}
    record CategoryInput(String name, Integer position) {}
    record ChannelInput(String name, Long categoryId, Integer position, boolean privateChannel) {}
    record InviteInput(int hours) {}
    record RoleInput(String role) {}

    @GetMapping("/servers")
    List<Map<String, Object>> servers(Accounts.Identity actor) {
        redis.touch(actor.id());
        return db.rows("SELECT " + Rooms.SERVER + """
                 FROM servers s JOIN members m ON m.server_id=s.id WHERE m.user_id=? AND NOT s.disabled
                 ORDER BY s.id
                """, actor.id());
    }

    @GetMapping("/unread")
    List<Map<String, Object>> unread(Accounts.Identity actor) {
        return db.rows("""
                SELECT c.server_id,c.id AS channel_id,unread.id AS first_unread_id
                FROM members me JOIN servers s ON s.id=me.server_id JOIN channels c ON c.server_id=s.id
                JOIN users viewer ON viewer.id=me.user_id
                """ + READ_POSITIONS + """
                WHERE me.user_id=? AND NOT s.disabled AND NOT c.archived AND NOT viewer.banned
                  AND (NOT c.private_channel OR me.role IN ('OWNER','ADMIN')) AND unread.id IS NOT NULL
                """, actor.id());
    }

    @PostMapping("/servers")
    Map<String, Object> create(Accounts.Identity actor, @RequestBody ServerInput body) {
        redis.limit("server-create", Long.toString(actor.id()), 20, 3600);
        return rooms.create(actor.id(), body.name(), body.iconUrl());
    }

    @PatchMapping("/servers/{id}")
    Map<String, Object> edit(Accounts.Identity actor, @PathVariable long id, @RequestBody ServerInput body) {
        return rooms.edit(id, actor.id(), body.name(), body.iconUrl());
    }

    @GetMapping("/servers/{id}")
    Map<String, Object> details(Accounts.Identity actor, @PathVariable long id) {
        var server = rooms.membership(id, actor.id());
        redis.touch(actor.id());
        server.put("categories", db.rows("SELECT id,name,position FROM categories WHERE server_id=? ORDER BY position,id", id));
        server.put("channels", db.rows("""
                SELECT c.id,c.name,c.category_id,c.position,c.private_channel,reading.last_read_message_id,
                  unread.id AS first_unread_id
                FROM channels c
                JOIN servers s ON s.id=c.server_id
                JOIN members me ON me.server_id=s.id AND me.user_id=?
                JOIN users viewer ON viewer.id=me.user_id
                """ + READ_POSITIONS + """
                WHERE c.server_id=? AND NOT s.disabled AND NOT c.archived AND NOT viewer.banned
                  AND (NOT c.private_channel OR me.role IN ('OWNER','ADMIN'))
                ORDER BY c.position,c.id
                """, actor.id(), id));
        var members = db.rows("""
                SELECT u.id,u.name,u.avatar_url,m.role FROM members m JOIN users u ON u.id=m.user_id
                WHERE m.server_id=? AND NOT u.banned ORDER BY u.name,u.id
                """, id);
        Set<Long> online = redis.online(members.stream().map(row -> (long) row.get("id")).toList());
        members.forEach(member -> member.put("online", online.contains(member.get("id"))));
        server.put("members", members);
        return server;
    }

    @PostMapping("/servers/{id}/categories")
    Map<String, Object> category(Accounts.Identity actor, @PathVariable long id, @RequestBody CategoryInput body) {
        return rooms.category(id, actor.id(), body.name());
    }

    @PatchMapping("/categories/{id}")
    Map<String, Object> editCategory(Accounts.Identity actor, @PathVariable long id, @RequestBody CategoryInput body) {
        return rooms.editCategory(id, actor.id(), body.name(), body.position());
    }

    @DeleteMapping("/categories/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void removeCategory(Accounts.Identity actor, @PathVariable long id) {
        rooms.removeCategory(id, actor.id());
    }

    @PostMapping("/servers/{id}/channels")
    Map<String, Object> channel(Accounts.Identity actor, @PathVariable long id, @RequestBody ChannelInput body) {
        return rooms.createChannel(id, actor.id(), body.name(), body.categoryId(), body.privateChannel());
    }

    @PatchMapping("/channels/{id}")
    Map<String, Object> editChannel(Accounts.Identity actor, @PathVariable long id, @RequestBody ChannelInput body) {
        return rooms.editChannel(id, actor.id(), body.name(), body.categoryId(), body.position(), body.privateChannel());
    }

    @DeleteMapping("/channels/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void removeChannel(Accounts.Identity actor, @PathVariable long id) {
        rooms.removeChannel(id, actor.id());
    }

    @GetMapping("/servers/{id}/invites")
    List<Map<String, Object>> invites(Accounts.Identity actor, @PathVariable long id) {
        rooms.manager(id, actor.id());
        return db.rows("SELECT code,expires_at FROM invites WHERE server_id=? AND expires_at>now() ORDER BY expires_at", id);
    }

    @PostMapping("/servers/{id}/invites")
    Map<String, Object> invite(Accounts.Identity actor, @PathVariable long id, @RequestBody InviteInput body) {
        return rooms.invite(id, actor.id(), body.hours());
    }

    @DeleteMapping("/servers/{id}/invites/{code}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void revoke(Accounts.Identity actor, @PathVariable long id, @PathVariable String code) {
        rooms.revoke(id, actor.id(), code);
    }

    @PostMapping("/invites/{code}/join")
    Map<String, Object> join(Accounts.Identity actor, @PathVariable String code) {
        redis.limit("invite-join", Long.toString(actor.id()), 40, 60);
        return rooms.join(code, actor.id());
    }

    @DeleteMapping("/servers/{id}/membership")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void leave(Accounts.Identity actor, @PathVariable long id) {
        rooms.member(id, actor.id(), actor.id(), null);
    }

    @DeleteMapping("/servers/{id}/members/{userId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(Accounts.Identity actor, @PathVariable long id, @PathVariable long userId) {
        rooms.member(id, actor.id(), userId, null);
    }

    @PatchMapping("/servers/{id}/members/{userId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void role(Accounts.Identity actor, @PathVariable long id, @PathVariable long userId, @RequestBody RoleInput body) {
        rooms.member(id, actor.id(), userId, Input.required(body.role(), 10, "角色"));
    }
}
