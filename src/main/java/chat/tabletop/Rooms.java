package chat.tabletop;

import static chat.tabletop.Permissions.MANAGE_CHANNELS;
import static chat.tabletop.Permissions.MANAGE_INVITES;
import static chat.tabletop.Permissions.MANAGE_MEMBERS;
import static chat.tabletop.Permissions.MANAGE_ROLES;
import static chat.tabletop.Permissions.MANAGE_SERVER;
import static chat.tabletop.Permissions.split;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@Service
class Rooms {
    record AccessChanged(Long serverId, Long formerMember) {
        AccessChanged() { this(null, null); }
        AccessChanged(long serverId) { this(serverId, null); }
    }
    static final String SERVER = "s.id,s.name,s.icon_url,m.role";
    static final String CHANNEL = "id,name,category_id,position,private_channel,kind";

    private final Database db;
    private final ApplicationEventPublisher events;
    private final Permissions permissions;

    Rooms(Database db, ApplicationEventPublisher events, Permissions permissions) {
        this.db = db;
        this.events = events;
        this.permissions = permissions;
    }

    Map<String, Object> membership(long server, long user) {
        var serverRow = db.one("SELECT " + SERVER + ", " + """
                 array_to_string(trpg_server_permissions(s.id,u.id), ',') AS permissions
                 FROM servers s JOIN members m ON m.server_id=s.id JOIN users u ON u.id=m.user_id
                 WHERE s.id=? AND m.user_id=? AND NOT s.disabled AND NOT u.banned
                """, server, user);
        serverRow.put("permissions", split(serverRow.get("permissions")));
        return serverRow;
    }

    void changed() {
        events.publishEvent(new AccessChanged());
    }

    void changed(long server) {
        events.publishEvent(new AccessChanged(server));
    }

    @Transactional
    Map<String, Object> create(long actor, String name, String url, MultipartFile file) {
        db.one("SELECT id FROM users WHERE id=? AND NOT banned FOR SHARE", actor);
        long id = (long) db.one("INSERT INTO servers(name,icon_url,owner_id) VALUES (?,?,?) RETURNING id",
                Input.required(name, 60, "服务器名称"), Input.imageUrl(url), actor).get("id");
        if (file != null) writeIcon(id, null, file);
        db.update("INSERT INTO members(server_id,user_id,role) VALUES (?,?,'OWNER')", id, actor);
        db.update("INSERT INTO channels(server_id,name,position) VALUES (?, '大厅', 0)", id);
        defaultCampaignLobby(id);
        return membership(id, actor);
    }

    @Transactional
    Map<String, Object> edit(long server, long actor, String name, String url, boolean keepIcon, MultipartFile file) {
        permissions.lockServer(server, actor).require(MANAGE_SERVER);
        permissions.requireRegularServer(server);
        db.update("UPDATE servers SET name=? WHERE id=?", Input.required(name, 60, "服务器名称"), server);
        if (!keepIcon) writeIcon(server, url, file);
        changed(server);
        return membership(server, actor);
    }

    private void writeIcon(long server, String url, MultipartFile file) {
        ServerIcon icon = file == null ? null : ServerIcon.compress(file);
        db.update("UPDATE servers SET icon_url=?,icon_content_type=?,icon_contents=? WHERE id=?",
                icon == null ? Input.imageUrl(url) : iconPath(server, UUID.randomUUID()),
                icon == null ? null : icon.contentType(), icon == null ? null : icon.contents(), server);
    }

    ResponseEntity<byte[]> icon(long server, long actor, UUID version) {
        var row = db.one("""
                SELECT s.icon_content_type,s.icon_contents FROM servers s
                JOIN members m ON m.server_id=s.id
                WHERE s.id=? AND m.user_id=? AND NOT s.disabled AND s.icon_url=? AND s.icon_contents IS NOT NULL
                """, server, actor, iconPath(server, version));
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType((String) row.get("iconContentType")))
                .header("X-Content-Type-Options", "nosniff")
                .body((byte[]) row.get("iconContents"));
    }

    private static String iconPath(long server, UUID version) {
        return "/api/servers/" + server + "/icon/" + version;
    }

    @Transactional
    Map<String, Object> category(long server, long actor, String name) {
        permissions.lockServer(server, actor).require(MANAGE_CHANNELS);
        permissions.requireRegularServer(server);
        var category = db.one("""
                INSERT INTO categories(server_id,name,position)
                SELECT ?,?,COALESCE(MAX(position)+1,0) FROM categories WHERE server_id=?
                RETURNING id,name,position
                """, server, Input.required(name, 60, "分类名称"), server);
        changed(server);
        return category;
    }

    @Transactional
    Map<String, Object> editCategory(long id, long actor, String name, Integer position) {
        long server = categoryServer(id);
        permissions.lockServer(server, actor).require(MANAGE_CHANNELS);
        permissions.requireRegularServer(server);
        db.update("UPDATE categories SET name=? WHERE id=?", Input.required(name, 60, "分类名称"), id);
        if (position != null) reorder("categories", "server_id=?", id, position, server);
        changed(server);
        return db.one("SELECT id,name,position FROM categories WHERE id=?", id);
    }

    @Transactional
    void removeCategory(long id, long actor) {
        long server = categoryServer(id);
        var authority = permissions.lockServer(server, actor);
        authority.require(MANAGE_CHANNELS);
        permissions.requireRegularServer(server);
        permissions.requireCategoryTransition(authority, id, authority.grants());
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
        changed(server);
    }

    private long categoryServer(long id) {
        return (long) db.one("SELECT server_id FROM categories WHERE id=?", id).get("serverId");
    }

    private void validateCategory(long server, Long category) {
        if (category != null) db.one("SELECT id FROM categories WHERE id=? AND server_id=?", category, server);
    }

    @Transactional
    Map<String, Object> createChannel(long server, long actor, String name, Long category, boolean restricted, String kind) {
        String type = kind == null ? "TEXT" : kind;
        if (!Set.of("TEXT", "TABLETOP", "TICKET").contains(type)) throw ApiException.invalid("无效的频道类型");
        permissions.lockServer(server, actor).require(MANAGE_CHANNELS);
        permissions.requireRegularServer(server);
        validateCategory(server, category);
        var channel = insertChannel(server, actor, name, category, restricted, type);
        if ("TABLETOP".equals(type)) {
            addCampaignEntry(server, defaultCampaignLobby(server), (long) channel.get("id"), (String) channel.get("name"), "");
        }
        changed(server);
        return channel;
    }

    Map<String, Object> insertChannel(long server, long actor, String name, Long category, boolean restricted, String type) {
        var channel = db.one("""
                INSERT INTO channels(server_id,category_id,name,private_channel,kind,position)
                SELECT ?,?,?,?,?,COALESCE(MAX(position)+1,0) FROM channels
                WHERE server_id=? AND category_id IS NOT DISTINCT FROM CAST(? AS bigint) AND NOT archived
                RETURNING
                """ + CHANNEL, server, category, Input.required(name, 60, "频道名称"), restricted, type, server, category);
        if ("TABLETOP".equals(type)) {
            db.update("UPDATE campaign_sessions SET host_id=? WHERE channel_id=?", actor, channel.get("id"));
        }
        return withChannelGrants(channel, actor);
    }

    void addCampaignEntry(long server, long lobby, long campaign, String title, String description) {
        db.update("INSERT INTO channel_tickets(server_id,board_id,campaign_id,title,description) VALUES (?,?,?,?,?)",
                server, lobby, campaign, title, description);
    }

    private long defaultCampaignLobby(long server) {
        return (long) db.one("SELECT trpg_default_campaign_lobby(?) AS id", server).get("id");
    }

    @Transactional
    Map<String, Object> editChannel(long id, long actor, String name, Long category, Integer position, Boolean requestedPrivacy) {
        var room = permissions.lockChannel(id, actor, MANAGE_CHANNELS);
        long server = (long) room.get("serverId");
        permissions.requireRegularServer(server);
        boolean previousPrivacy = (boolean) room.get("privateChannel");
        boolean restricted = requestedPrivacy == null ? previousPrivacy : requestedPrivacy;
        Long previousCategory = (Long) room.get("categoryId");
        boolean moved = !Objects.equals(previousCategory, category);
        if (restricted != previousPrivacy) {
            if ("TABLETOP".equals(room.get("kind"))) throw ApiException.invalid("请在团务设置中修改观众权限");
            permissions.server(server, actor).require(MANAGE_ROLES);
        }
        validateCategory(server, category);
        if (moved || restricted != previousPrivacy) {
            var authority = permissions.server(server, actor);
            var channelGrants = split(db.one("SELECT array_to_string(trpg_channel_role_permissions(?,?), ',') AS grants",
                    id, actor).get("grants"));
            permissions.requireCategoryTransition(authority, previousCategory, channelGrants);
            if (moved) permissions.requireCategoryTransition(authority, category, channelGrants);
        }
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
        changed(server);
        return withChannelGrants(db.one("SELECT " + CHANNEL + " FROM channels WHERE id=?", id), actor);
    }

    private Map<String, Object> withChannelGrants(Map<String, Object> channel, long user) {
        var row = db.one("SELECT array_to_string(trpg_channel_permissions(?,?), ',') AS permissions",
                channel.get("id"), user);
        channel.put("permissions", split(row.get("permissions")));
        return channel;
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
        var room = permissions.lockChannel(id, actor, MANAGE_CHANNELS);
        long server = (long) room.get("serverId");
        permissions.requireRegularServer(server);
        if ("TICKET".equals(room.get("kind")) && db.find("""
                SELECT 1 FROM channel_tickets t JOIN channels c ON c.id=t.campaign_id AND NOT c.archived
                WHERE t.board_id=? AND NOT EXISTS (
                    SELECT FROM channel_tickets other JOIN channels b ON b.id=other.board_id
                    WHERE other.campaign_id=t.campaign_id AND other.board_id<>t.board_id
                      AND b.kind='TICKET' AND NOT b.archived
                ) LIMIT 1
                """, id).isPresent()) {
            throw new ApiException(409, "请先将大厅内的跑团关联到其他大厅，或归档这些跑团");
        }
        db.update("UPDATE channels SET archived=true WHERE id=?", id);
        changed(server);
    }

    @Transactional
    Map<String, Object> invite(long server, long actor, int hours) {
        if (hours < 1 || hours > 168) throw ApiException.invalid("邀请有效期须为 1 至 168 小时");
        permissions.lockServer(server, actor).require(MANAGE_INVITES);
        permissions.requireRegularServer(server);
        return db.one("""
                INSERT INTO invites(code,server_id,expires_at)
                VALUES (?,?,now()+(? * interval '1 hour')) RETURNING code,expires_at
                """, Accounts.randomToken(), server, hours);
    }

    @Transactional
    void revoke(long server, long actor, String code) {
        permissions.lockServer(server, actor).require(MANAGE_INVITES);
        permissions.requireRegularServer(server);
        db.update("DELETE FROM invites WHERE server_id=? AND code=?", server, code);
    }

    @Transactional
    Map<String, Object> join(String code, long user) {
        var invite = db.find("SELECT server_id FROM invites WHERE code=? AND expires_at>now()", code)
                .orElseThrow(() -> new ApiException(404, "邀请不存在或已失效"));
        long server = (long) invite.get("serverId");
        db.one("SELECT id FROM servers WHERE id=? FOR UPDATE", server);
        db.one("SELECT id FROM users WHERE id=? AND NOT banned FOR SHARE", user);
        db.find("""
                SELECT i.code FROM invites i JOIN servers s ON s.id=i.server_id
                WHERE i.code=? AND i.expires_at>now() AND NOT s.disabled
                  AND NOT EXISTS(SELECT FROM public_campaigns pc WHERE pc.server_id=s.id)
                """, code).orElseThrow(() -> new ApiException(404, "邀请不存在或已失效"));
        if (db.update("INSERT INTO members(server_id,user_id,role) VALUES (?,?,'MEMBER') ON CONFLICT DO NOTHING",
                server, user) > 0) changed(server);
        return membership(server, user);
    }

    @Transactional
    void member(long server, long actor, long target, String role) {
        var authority = permissions.lockServer(server, actor);
        permissions.requireRegularServer(server);
        String targetRole = permissions.memberRole(server, target);
        if ("OWNER".equals(targetRole)) {
            throw ApiException.invalid("服主不能退出或被移除");
        }
        if (role == null) {
            if (actor != target) {
                authority.require(MANAGE_MEMBERS);
                if (!permissions.canManageMember(authority, target, targetRole)) throw ApiException.forbidden();
            }
            db.update("DELETE FROM members WHERE server_id=? AND user_id=?", server, target);
            events.publishEvent(new AccessChanged(server, target));
        } else {
            if (!authority.owner()) throw ApiException.forbidden();
            if (!Set.of("MEMBER", "ADMIN").contains(role)) throw ApiException.invalid("无效的成员角色");
            db.update("UPDATE members SET role=? WHERE server_id=? AND user_id=?", role, server, target);
            changed(server);
        }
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
    private final Permissions permissions;

    RoomsController(Database db, Rooms rooms, RedisState redis, Permissions permissions) {
        this.db = db;
        this.rooms = rooms;
        this.redis = redis;
        this.permissions = permissions;
    }

    record ServerInput(String name, String iconUrl, boolean keepIcon) {}
    record CategoryInput(String name, Integer position) {}
    record ChannelInput(String name, Long categoryId, Integer position, Boolean privateChannel, String kind) {}
    record InviteInput(int hours) {}
    record RoleInput(String role) {}

    @GetMapping("/servers")
    List<Map<String, Object>> servers(Accounts.Identity actor) {
        redis.touch(actor.id());
        return db.rows("SELECT " + Rooms.SERVER + """
                 FROM servers s JOIN members m ON m.server_id=s.id WHERE m.user_id=? AND NOT s.disabled
                 AND NOT EXISTS(SELECT FROM public_campaigns pc WHERE pc.server_id=s.id)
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
                  AND 'VIEW_CHANNEL'=ANY(trpg_channel_permissions(c.id,me.user_id)) AND unread.id IS NOT NULL
                """, actor.id());
    }

    @PostMapping(path = "/servers", consumes = MediaType.APPLICATION_JSON_VALUE)
    Map<String, Object> create(Accounts.Identity actor, @RequestBody ServerInput body) {
        redis.limit("server-create", Long.toString(actor.id()), 20, 3600);
        return rooms.create(actor.id(), body.name(), body.iconUrl(), null);
    }

    @PostMapping(path = "/servers", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    Map<String, Object> createWithIcon(Accounts.Identity actor, @RequestPart("name") String name,
                                       @RequestPart("icon") MultipartFile icon) {
        redis.limit("server-create", Long.toString(actor.id()), 20, 3600);
        return rooms.create(actor.id(), name, null, icon);
    }

    @PatchMapping(path = "/servers/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    Map<String, Object> edit(Accounts.Identity actor, @PathVariable long id, @RequestBody ServerInput body) {
        return rooms.edit(id, actor.id(), body.name(), body.iconUrl(), body.keepIcon(), null);
    }

    @PatchMapping(path = "/servers/{id}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    Map<String, Object> editWithIcon(Accounts.Identity actor, @PathVariable long id, @RequestPart("name") String name,
                                     @RequestPart("icon") MultipartFile icon) {
        redis.limit("server-icon-upload", Long.toString(actor.id()), 12, 60);
        return rooms.edit(id, actor.id(), name, null, false, icon);
    }

    @GetMapping("/servers/{id}/icon/{version}")
    ResponseEntity<byte[]> icon(Accounts.Identity actor, @PathVariable long id, @PathVariable UUID version) {
        return rooms.icon(id, actor.id(), version);
    }

    @GetMapping("/servers/{id}")
    Map<String, Object> details(Accounts.Identity actor, @PathVariable long id) {
        var server = rooms.membership(id, actor.id());
        Long publicCampaignId = permissions.publicCampaignId(id);
        if (publicCampaignId != null) server.put("publicCampaignId", publicCampaignId);
        redis.touch(actor.id());
        var channels = db.rows("""
                SELECT c.id,c.name,c.category_id,c.position,c.private_channel,c.kind,reading.last_read_message_id,
                  unread.id AS first_unread_id,array_to_string(access.grants, ',') AS permissions
                FROM channels c
                JOIN servers s ON s.id=c.server_id
                JOIN members me ON me.server_id=s.id AND me.user_id=?
                JOIN users viewer ON viewer.id=me.user_id
                CROSS JOIN LATERAL (SELECT trpg_channel_permissions(c.id,me.user_id) AS grants) access
                """ + READ_POSITIONS + """
                WHERE c.server_id=? AND NOT s.disabled AND NOT c.archived AND NOT viewer.banned
                  AND 'VIEW_CHANNEL'=ANY(access.grants)
                ORDER BY c.position,c.id
                """, actor.id(), id).stream().map(channel -> {
                    channel.put("permissions", split(channel.get("permissions")));
                    return channel;
                }).toList();
        server.put("channels", channels);
        var visibleIds = channels.stream().map(channel -> channel.get("id")).collect(Collectors.toSet());
        var campaignLobbies = db.rows("""
                SELECT t.board_id AS lobby_id,t.campaign_id AS channel_id FROM channel_tickets t
                JOIN channels b ON b.id=t.board_id AND b.kind='TICKET'
                JOIN channels c ON c.id=t.campaign_id AND c.kind='TABLETOP'
                WHERE t.server_id=? ORDER BY t.board_id,t.id
                """, id).stream().filter(entry -> visibleIds.contains(entry.get("lobbyId"))
                        && visibleIds.contains(entry.get("channelId"))).toList();
        server.put("campaignLobbies", campaignLobbies);
        server.put("characterWorkshop", false);
        server.put("ruleDice", true);
        var grants = (List<?>) server.get("permissions");
        boolean managesCategories = grants.contains(MANAGE_ROLES) || grants.contains(MANAGE_CHANNELS);
        var visibleCategories = channels.stream().map(channel -> channel.get("categoryId"))
                .filter(Objects::nonNull).collect(Collectors.toSet());
        var categories = db.rows("""
                SELECT g.id,g.name,g.position,EXISTS (
                    SELECT FROM category_role_overrides o JOIN server_roles r ON r.id=o.role_id
                    JOIN members m ON m.server_id=r.server_id AND m.user_id=?
                    WHERE o.category_id=g.id AND m.role<>'OWNER' AND 'VIEW_CHANNEL'=ANY(o.deny_permissions)
                      AND (r.builtin_key=m.role OR EXISTS (
                          SELECT FROM member_roles a WHERE a.role_id=r.id AND a.user_id=m.user_id
                      ))
                ) AS view_denied
                FROM categories g WHERE g.server_id=? ORDER BY g.position,g.id
                """, actor.id(), id).stream().filter(category -> {
                    var denied = Boolean.TRUE.equals(category.remove("viewDenied"));
                    return managesCategories || !denied || visibleCategories.contains(category.get("id"));
                }).toList();
        server.put("categories", categories);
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
        return rooms.createChannel(id, actor.id(), body.name(), body.categoryId(), Boolean.TRUE.equals(body.privateChannel()), body.kind());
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
        permissions.server(id, actor.id()).require(MANAGE_INVITES);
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
