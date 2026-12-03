package chat.tabletop;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Service
class Campaigns {
    private static final String SIDE_FIELDS = "m.id,m.channel_id,m.author_id,u.name AS author_name,u.avatar_url,m.body,m.created_at";
    private final Database db;
    private final Permissions permissions;
    private final ApplicationEventPublisher events;
    private final Tabletop tabletop;

    Campaigns(Database db, Permissions permissions, ApplicationEventPublisher events, Tabletop tabletop) {
        this.db = db;
        this.permissions = permissions;
        this.events = events;
        this.tabletop = tabletop;
    }

    record RoomInfo(String description, String schedule, String format, boolean beginnerFriendly) {}

    record State(Map<String,Object> host, List<Map<String,Object>> admins, boolean audienceAllowed,
                 boolean started, String myRole, String myStatus, boolean canManage, boolean canAssignAdmins,
                 List<Map<String,Object>> participants, List<Map<String,Object>> announcements, boolean playSessionsEnabled,
                 boolean characterChecksEnabled, String ruleSystem, boolean canEditInfo, RoomInfo roomInfo,
                 List<Map<String,Object>> roster, List<String> toolPanels, boolean characterBindingsEnabled) {}

    Map<String,Object> scope(long channel, long actor, boolean lock, boolean requireView) {
        if (requireView) permissions.requireChannel(channel, actor, Permissions.VIEW_CHANNEL);
        var room = db.one("""
                SELECT c.server_id,c.kind,m.role,cs.host_id,cs.audience_allowed,cs.started,cs.rule_system,pc.id AS public_campaign_id,
                  cs.room_description,cs.room_schedule,cs.room_format,cs.room_beginner_friendly,
                  EXISTS(SELECT FROM campaign_admins a WHERE a.channel_id=c.id AND a.user_id=m.user_id) AS campaign_admin
                FROM channels c JOIN servers s ON s.id=c.server_id
                JOIN members m ON m.server_id=c.server_id AND m.user_id=?
                JOIN users u ON u.id=m.user_id JOIN campaign_sessions cs ON cs.channel_id=c.id
                LEFT JOIN public_campaigns pc ON pc.channel_id=c.id
                WHERE c.id=? AND c.kind='TABLETOP' AND NOT c.archived AND NOT s.disabled AND NOT u.banned
                """, actor, channel);
        if (lock) {
            // All role, membership, channel and session writes serialize on the server row.
            permissions.lockServer((long) room.get("serverId"), actor);
            return scope(channel, actor, false, requireView);
        }
        return room;
    }

    private boolean canAssign(Map<String,Object> scope, long actor) {
        return "OWNER".equals(scope.get("role")) || Long.valueOf(actor).equals(scope.get("hostId"));
    }

    boolean canManage(Map<String,Object> scope, long actor) {
        return canAssign(scope, actor) || Boolean.TRUE.equals(scope.get("campaignAdmin"));
    }

    private Map<String,Object> manage(long channel, long actor) {
        var scope = scope(channel, actor, true, true);
        if (!canManage(scope, actor)) throw ApiException.forbidden();
        return scope;
    }

    @Transactional(readOnly = true)
    State state(long channel, long actor) {
        return readState(channel, actor, scope(channel, actor, false, true));
    }

    private State readState(long channel, long actor, Map<String,Object> scope) {
        boolean serverCampaign = scope.get("publicCampaignId") == null;
        boolean assign = canAssign(scope, actor) && serverCampaign;
        boolean manage = canManage(scope, actor);
        var participant = db.find("SELECT status FROM campaign_participants WHERE channel_id=? AND user_id=?", channel, actor);
        String status = participant.map(row -> (String) row.get("status")).orElse(null);
        String role = Long.valueOf(actor).equals(scope.get("hostId")) ? "HOST"
                : manage ? "ADMIN" : "PLAYER".equals(status) ? "PLAYER" : "AUDIENCE";
        var host = db.find("SELECT id,name FROM users WHERE id=?", scope.get("hostId")).orElse(null);
        var admins = db.rows("""
                SELECT u.id,u.name FROM campaign_admins a JOIN users u ON u.id=a.user_id
                WHERE a.channel_id=? AND NOT u.banned ORDER BY u.name,u.id
                """, channel);
        var participants = manage ? db.rows("""
                SELECT u.id,u.name,p.status FROM campaign_participants p JOIN users u ON u.id=p.user_id
                WHERE p.channel_id=? AND NOT u.banned ORDER BY p.status,u.name,u.id
                """, channel) : List.<Map<String,Object>>of();
        var roster = db.rows("""
                SELECT u.id,u.name,u.avatar_url,
                    CASE WHEN u.id=cs.host_id THEN 'HOST'
                         WHEN m.role='OWNER' OR a.user_id IS NOT NULL THEN 'ADMIN'
                         WHEN p.status='PLAYER' THEN 'PLAYER' ELSE 'AUDIENCE' END AS role
                FROM campaign_sessions cs JOIN channels c ON c.id=cs.channel_id
                JOIN members m ON m.server_id=c.server_id
                JOIN users u ON u.id=m.user_id
                LEFT JOIN campaign_admins a ON a.channel_id=cs.channel_id AND a.user_id=u.id
                LEFT JOIN campaign_participants p ON p.channel_id=cs.channel_id AND p.user_id=u.id
                WHERE cs.channel_id=? AND NOT u.banned AND 'VIEW_CHANNEL'=ANY(trpg_channel_permissions(cs.channel_id,u.id))
                ORDER BY u.name,u.id
                """, channel);
        RoomInfo roomInfo = serverCampaign ? new RoomInfo((String) scope.get("roomDescription"), (String) scope.get("roomSchedule"),
                (String) scope.get("roomFormat"), (boolean) scope.get("roomBeginnerFriendly")) : null;
        return new State(host, admins, (boolean) scope.get("audienceAllowed"), (boolean) scope.get("started"),
                role, "PLAYER".equals(status) ? null : status, manage, assign, participants, notices(channel), true, true,
                (String) scope.get("ruleSystem"), assign, roomInfo, roster, tabletop.settings(channel).panels(), true);
    }

    @Transactional
    State update(long channel, long actor, JsonNode body) {
        var scope = manage(channel, actor);
        if (!body.isObject() || !body.has("hostId") && !body.has("adminIds")
                && !body.has("audienceAllowed") && !body.has("started") && !body.has("ruleSystem")
                && !body.has("roomInfo") && !body.has("title")) {
            throw ApiException.invalid("请选择要更新的跑团设置");
        }
        if ((body.has("hostId") || body.has("adminIds") || body.has("roomInfo") || body.has("ruleSystem") || body.has("title"))
                && !canAssign(scope, actor)) throw ApiException.forbidden();
        if (scope.get("publicCampaignId") != null && (body.has("hostId") || body.has("adminIds")
                || body.has("audienceAllowed") || body.has("ruleSystem") || body.has("roomInfo") || body.has("title"))) throw ApiException.forbidden();
        long server = (long) scope.get("serverId");
        if (body.has("hostId")) {
            long target = userId(body.get("hostId"));
            member(server, target);
            db.update("UPDATE campaign_sessions SET host_id=? WHERE channel_id=?", target, channel);
        }
        if (body.has("adminIds")) {
            var ids = body.get("adminIds");
            if (!ids.isArray() || ids.size() > 100) throw ApiException.invalid("请选择有效的跑团管理员");
            var targets = new ArrayList<Long>();
            for (var id : ids) {
                long target = userId(id);
                member(server, target);
                if (!targets.contains(target)) targets.add(target);
            }
            db.update("DELETE FROM campaign_admins WHERE channel_id=?", channel);
            for (long target : targets) db.update("INSERT INTO campaign_admins(channel_id,server_id,user_id) VALUES (?,?,?)", channel, server, target);
        }
        if (body.has("audienceAllowed")) {
            boolean allowed = bool(body.get("audienceAllowed"));
            db.update("UPDATE campaign_sessions SET audience_allowed=?,legacy_access=false WHERE channel_id=?", allowed, channel);
            db.update("UPDATE channels SET private_channel=? WHERE id=?", !allowed, channel);
        }
        if (body.has("started")) db.update("UPDATE campaign_sessions SET started=? WHERE channel_id=?", bool(body.get("started")), channel);
        if (body.has("title")) db.update("UPDATE channels SET name=? WHERE id=?", Input.required(body.get("title").textValue(), 60, "团名"), channel);
        if (body.has("roomInfo")) {
            RoomInfo roomInfo = roomInfo(body.get("roomInfo"));
            db.update("UPDATE campaign_sessions SET room_description=?,room_schedule=?,room_format=?,room_beginner_friendly=? WHERE channel_id=?",
                    roomInfo.description(), roomInfo.schedule(), roomInfo.format(), roomInfo.beginnerFriendly(), channel);
        }
        if (body.has("ruleSystem")) {
            JsonNode value = body.get("ruleSystem");
            String ruleSystem = value.isNull() ? null : value.textValue();
            if (!value.isNull() && !"COC7".equals(ruleSystem) && !"DND2024".equals(ruleSystem)) {
                throw ApiException.invalid("跑团规则仅支持 CoC 第七版和 D&D 2024");
            }
            if (!Objects.equals(scope.get("ruleSystem"), ruleSystem)) {
                db.update("UPDATE campaign_sessions SET rule_system=? WHERE channel_id=?", ruleSystem, channel);
                db.update("""
                        UPDATE campaign_play_characters p SET active_for_checks=false
                        FROM campaign_play_sessions s WHERE s.id=p.session_id AND s.channel_id=p.channel_id
                          AND p.channel_id=? AND s.ended_at IS NULL AND p.active_for_checks
                        """, channel);
            }
        }
        changed(channel, server);
        // A transferring host can lose access immediately; return the committed settings without reauthorizing.
        return readState(channel, actor, scope(channel, actor, false, false));
    }

    @Transactional
    State apply(long channel, long actor) {
        var scope = scope(channel, actor, true, true);
        requireLegacyRecruitment(scope);
        if (canManage(scope, actor)) throw ApiException.invalid("主持人和管理员无需申请玩家");
        var current = db.find("SELECT status FROM campaign_participants WHERE channel_id=? AND user_id=?", channel, actor);
        if (current.isPresent() && !"APPLIED".equals(current.get().get("status"))) throw ApiException.invalid("你已是玩家或已有待处理邀请");
        db.update("""
                INSERT INTO campaign_participants(channel_id,server_id,user_id,status) VALUES (?,?,?,'APPLIED')
                ON CONFLICT (channel_id,user_id) DO NOTHING
                """, channel, scope.get("serverId"), actor);
        changed(channel, (long) scope.get("serverId"));
        return readState(channel, actor, scope);
    }

    @Transactional
    State player(long channel, long actor, long target, String action) {
        var scope = manage(channel, actor);
        requireLegacyRecruitment(scope);
        long server = (long) scope.get("serverId");
        member(server, target);
        if (Long.valueOf(target).equals(scope.get("hostId")) || db.find("SELECT user_id FROM campaign_admins WHERE channel_id=? AND user_id=?", channel, target).isPresent()) {
            throw ApiException.invalid("主持人和管理员无需设置为玩家");
        }
        if ("REMOVE".equals(action)) {
            db.update("DELETE FROM campaign_participants WHERE channel_id=? AND user_id=?", channel, target);
        } else if ("APPROVE".equals(action)) {
            if (db.update("UPDATE campaign_participants SET status='PLAYER' WHERE channel_id=? AND user_id=? AND status='APPLIED'", channel, target) == 0) {
                throw ApiException.invalid("该成员没有待处理的玩家申请");
            }
        } else if ("INVITE".equals(action)) {
            db.update("""
                    INSERT INTO campaign_participants(channel_id,server_id,user_id,status) VALUES (?,?,?,'INVITED')
                    ON CONFLICT (channel_id,user_id) DO UPDATE SET status='INVITED'
                    WHERE campaign_participants.status<>'PLAYER'
                    """, channel, server, target);
        } else throw ApiException.invalid("无效的玩家操作");
        changed(channel, server);
        return readState(channel, actor, scope);
    }

    @Transactional
    void respond(long channel, long actor, boolean accept) {
        // Invitation holders must be able to respond before private-channel VIEW is granted.
        var scope = scope(channel, actor, true, false);
        requireLegacyRecruitment(scope);
        int updated = accept
                ? db.update("UPDATE campaign_participants SET status='PLAYER' WHERE channel_id=? AND user_id=? AND status='INVITED'", channel, actor)
                : db.update("DELETE FROM campaign_participants WHERE channel_id=? AND user_id=? AND status='INVITED'", channel, actor);
        if (updated == 0) throw ApiException.invalid("没有待处理的跑团邀请");
        changed(channel, (long) scope.get("serverId"));
    }

    @Transactional(readOnly = true)
    List<Map<String,Object>> invitations(long server, long actor) {
        permissions.server(server, actor);
        return db.rows("""
                SELECT c.id AS channel_id,c.name AS channel_name FROM campaign_participants p
                JOIN channels c ON c.id=p.channel_id JOIN users u ON u.id=p.user_id
                WHERE p.server_id=? AND p.user_id=? AND p.status='INVITED' AND NOT c.archived AND NOT u.banned
                ORDER BY c.id
                """, server, actor);
    }

    @Transactional(readOnly = true)
    List<Map<String,Object>> sideMessages(long channel, long actor, Long before) {
        scope(channel, actor, false, true);
        String query = "SELECT " + SIDE_FIELDS + " FROM campaign_side_messages m JOIN users u ON u.id=m.author_id WHERE m.channel_id=?";
        var rows = before == null ? db.rows(query + " ORDER BY m.id DESC LIMIT 50", channel)
                : db.rows(query + " AND m.id<? ORDER BY m.id DESC LIMIT 50", channel, before);
        return rows.reversed();
    }

    @Transactional
    Map<String,Object> sendSide(long channel, long actor, String body) {
        var scope = scope(channel, actor, true, true);
        var row = db.one("INSERT INTO campaign_side_messages(channel_id,author_id,body) VALUES (?,?,?) RETURNING id", channel, actor, Input.required(body, 4000, "场外消息"));
        events.publishEvent(new Tabletop.Changed(channel));
        return db.one("SELECT " + SIDE_FIELDS + " FROM campaign_side_messages m JOIN users u ON u.id=m.author_id WHERE m.id=?", row.get("id"));
    }

    private List<Map<String,Object>> notices(long channel) {
        return db.rows("""
                SELECT a.id,a.author_id,u.name AS author_name,a.body,a.created_at
                FROM campaign_announcements a JOIN users u ON u.id=a.author_id
                WHERE a.channel_id=? ORDER BY a.id DESC LIMIT 100
                """, channel);
    }

    @Transactional(readOnly = true)
    List<Map<String,Object>> announcements(long channel, long actor) {
        scope(channel, actor, false, true);
        return notices(channel);
    }

    @Transactional
    Map<String,Object> announce(long channel, long actor, String body) {
        var scope = manage(channel, actor);
        long count = (long) db.one("SELECT count(*) AS count FROM campaign_announcements WHERE channel_id=?", channel).get("count");
        if (count >= 100) throw ApiException.invalid("公告板最多保留 100 条公告，请先删除旧公告");
        var notice = db.one("INSERT INTO campaign_announcements(channel_id,author_id,body) VALUES (?,?,?) RETURNING id", channel, actor, Input.required(body, 4000, "公告"));
        events.publishEvent(new Tabletop.Changed(channel));
        return db.one("SELECT a.id,a.author_id,u.name AS author_name,a.body,a.created_at FROM campaign_announcements a JOIN users u ON u.id=a.author_id WHERE a.id=?", notice.get("id"));
    }

    @Transactional
    void deleteAnnouncement(long channel, long actor, long notice) {
        var scope = manage(channel, actor);
        db.update("DELETE FROM campaign_announcements WHERE channel_id=? AND id=?", channel, notice);
        events.publishEvent(new Tabletop.Changed(channel));
    }

    private void changed(long channel, long server) {
        events.publishEvent(new Rooms.AccessChanged(server));
        events.publishEvent(new Tabletop.Changed(channel));
    }

    private void member(long server, long user) {
        db.one("SELECT m.user_id FROM members m JOIN users u ON u.id=m.user_id WHERE m.server_id=? AND m.user_id=? AND NOT u.banned", server, user);
    }

    private static void requireLegacyRecruitment(Map<String,Object> scope) {
        if (scope.get("publicCampaignId") != null) throw ApiException.forbidden();
    }

    private static long userId(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() <= 0) throw ApiException.invalid("请选择有效的成员");
        return value.longValue();
    }

    private static RoomInfo roomInfo(JsonNode value) {
        if (!value.isObject() || !value.has("format") || !value.has("beginnerFriendly")) {
            throw ApiException.invalid("请填写跑团信息");
        }
        JsonNode format = value.get("format");
        String formatName = format.textValue();
        if (!format.isNull() && (!format.isTextual() || !Set.of("ONE_SHOT", "SHORT", "LONG").contains(formatName))) {
            throw ApiException.invalid("请选择有效的团型");
        }
        return new RoomInfo(infoText(value.get("description"), 500, "模组简介"), infoText(value.get("schedule"), 60, "开团时间"),
                formatName, bool(value.get("beginnerFriendly")));
    }

    private static String infoText(JsonNode value, int limit, String field) {
        if (value == null || !value.isTextual()) throw ApiException.invalid(field + "须为文本");
        return value.textValue().isBlank() ? "" : Input.required(value.textValue(), limit, field);
    }

    private static boolean bool(JsonNode value) {
        if (!value.isBoolean()) throw ApiException.invalid("设置值须为布尔值");
        return value.booleanValue();
    }
}

@RestController
@RequestMapping("/api")
class CampaignsController {
    private final Campaigns campaigns;
    private final RedisState redis;
    CampaignsController(Campaigns campaigns, RedisState redis) { this.campaigns = campaigns; this.redis = redis; }
    record PlayerInput(String action) {}
    record ResponseInput(Boolean accept) {}
    record BodyInput(String body) {}

    @GetMapping("/channels/{channel}/campaign")
    Campaigns.State state(Accounts.Identity actor, @PathVariable long channel) { return campaigns.state(channel, actor.id()); }
    @PatchMapping("/channels/{channel}/campaign")
    Campaigns.State update(Accounts.Identity actor, @PathVariable long channel, @RequestBody JsonNode body) { return campaigns.update(channel, actor.id(), body); }
    @PostMapping("/channels/{channel}/campaign/applications")
    Campaigns.State apply(Accounts.Identity actor, @PathVariable long channel) { return campaigns.apply(channel, actor.id()); }
    @PutMapping("/channels/{channel}/campaign/players/{user}")
    Campaigns.State player(Accounts.Identity actor, @PathVariable long channel, @PathVariable long user, @RequestBody PlayerInput body) { return campaigns.player(channel, actor.id(), user, body.action()); }
    @RequestMapping(value="/channels/{channel}/campaign/invitations/respond", method={RequestMethod.POST,RequestMethod.PUT})
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void respond(Accounts.Identity actor, @PathVariable long channel, @RequestBody ResponseInput body) {
        if (body.accept() == null) throw ApiException.invalid("请选择接受或拒绝邀请");
        campaigns.respond(channel, actor.id(), body.accept());
    }
    @GetMapping("/servers/{server}/campaign-invitations")
    List<Map<String,Object>> invitations(Accounts.Identity actor, @PathVariable long server) { return campaigns.invitations(server, actor.id()); }
    @GetMapping("/channels/{channel}/campaign/side-messages")
    List<Map<String,Object>> side(Accounts.Identity actor, @PathVariable long channel, @RequestParam(required=false) Long before) { return campaigns.sideMessages(channel, actor.id(), before); }
    @PostMapping("/channels/{channel}/campaign/side-messages")
    Map<String,Object> side(Accounts.Identity actor, @PathVariable long channel, @RequestBody BodyInput body) {
        redis.limit("campaign-side", Long.toString(actor.id()), 60, 60);
        return campaigns.sendSide(channel, actor.id(), body.body());
    }
    @GetMapping("/channels/{channel}/campaign/announcements")
    List<Map<String,Object>> announcements(Accounts.Identity actor, @PathVariable long channel) { return campaigns.announcements(channel, actor.id()); }
    @PostMapping("/channels/{channel}/campaign/announcements")
    Map<String,Object> announce(Accounts.Identity actor, @PathVariable long channel, @RequestBody BodyInput body) { return campaigns.announce(channel, actor.id(), body.body()); }
    @DeleteMapping("/channels/{channel}/campaign/announcements/{notice}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteAnnouncement(Accounts.Identity actor, @PathVariable long channel, @PathVariable long notice) { campaigns.deleteAnnouncement(channel, actor.id(), notice); }
}
