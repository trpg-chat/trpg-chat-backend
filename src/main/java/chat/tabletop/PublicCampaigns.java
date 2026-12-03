package chat.tabletop;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.context.ApplicationEventPublisher;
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
import org.springframework.web.bind.annotation.RestController;

@Service
class PublicCampaigns {
    private static final String SUMMARY = """
            SELECT pc.id,c.name AS title,pc.description,cs.rule_system,pc.format,pc.beginner_friendly,
                pc.schedule,pc.capacity,counted.players AS player_count,pc.visibility,pc.require_character,
                cs.audience_allowed,pc.recruiting,cs.started,host.name AS host_name,s.owner_id=viewer.id AS can_manage,
                invite.user_id IS NOT NULL AS invited,app.status AS application_status,
                CASE WHEN m.user_id IS NULL THEN false
                    ELSE 'VIEW_CHANNEL'=ANY(trpg_channel_permissions(c.id,viewer.id)) END AS can_enter,
                s.id AS server_id,c.id AS channel_id
            FROM public_campaigns pc JOIN channels c ON c.id=pc.channel_id
            JOIN servers s ON s.id=pc.server_id JOIN campaign_sessions cs ON cs.channel_id=c.id
            JOIN users host ON host.id=s.owner_id JOIN users viewer ON viewer.id=? AND NOT viewer.banned
            LEFT JOIN public_campaign_invitations invite ON invite.campaign_id=pc.id AND invite.user_id=viewer.id
            LEFT JOIN public_campaign_applications app ON app.campaign_id=pc.id AND app.user_id=viewer.id AND app.status<>'WITHDRAWN'
            LEFT JOIN members m ON m.server_id=s.id AND m.user_id=viewer.id
            CROSS JOIN LATERAL (
                SELECT count(*)::integer AS players FROM campaign_participants p
                WHERE p.channel_id=c.id AND p.status='PLAYER'
            ) counted
            WHERE NOT c.archived AND NOT s.disabled
              AND (pc.visibility='PUBLIC' OR invite.user_id IS NOT NULL OR m.user_id IS NOT NULL)
            """;
    private static final String APPLICATION = """
            status,note,character_name,feedback,revision
            """;
    private static final Set<String> RULES = Set.of("COC7", "DND2024");
    private static final Set<String> FORMATS = Set.of("ONE_SHOT", "SHORT", "LONG");
    private static final Set<String> VISIBILITIES = Set.of("PUBLIC", "PRIVATE");

    record ApplicationInput(String note, Long characterId) {}
    record Review(String decision, String feedback, Integer revision) {}
    record Invitation(String name) {}

    private final Database db;
    private final Rooms rooms;
    private final ObjectMapper json;
    private final ApplicationEventPublisher events;

    PublicCampaigns(Database db, Rooms rooms, ObjectMapper json, ApplicationEventPublisher events) {
        this.db = db;
        this.rooms = rooms;
        this.json = json;
        this.events = events;
    }

    @Transactional(readOnly = true)
    List<Map<String, Object>> list(long actor) {
        return db.rows(SUMMARY + " ORDER BY pc.id DESC", actor).stream().map(this::summary).toList();
    }

    @Transactional(readOnly = true)
    Map<String, Object> detail(long id, long actor) {
        var row = scope(id, actor);
        var result = summary(row);
        if (is(row, "canEnter")) {
            result.put("serverId", row.get("serverId"));
            result.put("channelId", row.get("channelId"));
            result.put("roster", roster(row));
        }
        db.find("SELECT " + APPLICATION + " FROM public_campaign_applications WHERE campaign_id=? AND user_id=? AND status<>'WITHDRAWN'",
                id, actor).ifPresent(application -> result.put("application", application));
        if (is(row, "canManage")) {
            result.put("applications", db.rows("""
                    SELECT a.user_id,u.name AS user_name,%s,a.character_snapshot::text AS character_snapshot
                    FROM public_campaign_applications a JOIN users u ON u.id=a.user_id
                    WHERE a.campaign_id=? AND a.status<>'WITHDRAWN' AND NOT u.banned
                    ORDER BY CASE a.status WHEN 'PENDING' THEN 0 WHEN 'REVISION' THEN 1 ELSE 2 END,a.user_id
                    """.formatted(APPLICATION), id).stream().map(this::decodeSnapshot).toList());
        }
        return result;
    }

    private Map<String, Object> summary(Map<String, Object> row) {
        var result = new LinkedHashMap<>(row);
        result.remove("serverId");
        result.remove("channelId");
        return result;
    }

    private List<Map<String, Object>> roster(Map<String, Object> row) {
        return db.rows("""
                SELECT u.id,u.name,CASE WHEN s.owner_id=u.id THEN 'HOST' ELSE 'PLAYER' END AS role
                FROM servers s JOIN members m ON m.server_id=s.id JOIN users u ON u.id=m.user_id
                LEFT JOIN campaign_participants p ON p.channel_id=? AND p.user_id=u.id
                WHERE s.id=? AND NOT u.banned AND (s.owner_id=u.id OR p.status='PLAYER')
                ORDER BY s.owner_id=u.id DESC,u.name,u.id
                """, row.get("channelId"), row.get("serverId"));
    }

    private Map<String, Object> decodeSnapshot(Map<String, Object> app) {
        String snapshot = (String) app.get("characterSnapshot");
        if (snapshot == null) return app;
        try {
            app.put("characterSnapshot", json.readTree(snapshot));
            return app;
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Invalid stored campaign character snapshot", error);
        }
    }

    private Map<String, Object> scope(long id, long actor) {
        return db.one(SUMMARY + " AND pc.id=?", actor, id);
    }

    private Map<String, Object> locked(long id, long actor, long otherActor) {
        // Use the same lock order as channel and account moderation writes.
        db.one("""
                SELECT s.id FROM public_campaigns pc JOIN servers s ON s.id=pc.server_id
                WHERE pc.id=? AND NOT s.disabled AND (pc.visibility='PUBLIC' OR EXISTS (
                    SELECT FROM members m WHERE m.server_id=s.id AND m.user_id=?
                ) OR EXISTS (
                    SELECT FROM public_campaign_invitations i WHERE i.campaign_id=pc.id AND i.user_id=?
                )) FOR UPDATE OF s
                """, id, actor, actor);
        var users = db.rows("SELECT id FROM users WHERE id IN (?,?) AND NOT banned ORDER BY id FOR SHARE",
                actor, otherActor);
        if (users.size() != (actor == otherActor ? 1 : 2)) throw ApiException.missing();
        return scope(id, actor);
    }

    private void lockActor(long actor) {
        db.one("SELECT id FROM users WHERE id=? AND NOT banned FOR SHARE", actor);
    }

    private Map<String, Object> manage(long id, long actor) {
        return manage(id, actor, actor);
    }

    private Map<String, Object> manage(long id, long actor, long otherActor) {
        var row = locked(id, actor, otherActor);
        if (!is(row, "canManage")) throw ApiException.forbidden();
        return row;
    }

    @Transactional
    Map<String, Object> create(long actor, JsonNode body) {
        var settings = Settings.parse(body, Map.of());
        lockActor(actor);
        long server = (long) db.one("INSERT INTO servers(name,owner_id) VALUES (?,?) RETURNING id",
                settings.title(), actor).get("id");
        db.update("INSERT INTO members(server_id,user_id,role) VALUES (?,?,'OWNER')", server, actor);
        long channel = (long) rooms.insertChannel(server, actor, settings.title(), null,
                !settings.audienceAllowed(), "TABLETOP").get("id");
        db.update("UPDATE campaign_sessions SET rule_system=? WHERE channel_id=?", settings.ruleSystem(), channel);
        long id = (long) db.one("""
                INSERT INTO public_campaigns(server_id,channel_id,description,schedule,format,beginner_friendly,
                    capacity,visibility,require_character,recruiting)
                VALUES (?,?,?,?,?,?,?,?,?,?) RETURNING id
                """, server, channel, settings.description(), settings.schedule(), settings.format(),
                settings.beginnerFriendly(), settings.capacity(), settings.visibility(),
                settings.requireCharacter(), settings.recruiting()).get("id");
        rooms.changed(server);
        return detail(id, actor);
    }

    @Transactional
    Map<String, Object> update(long id, long actor, JsonNode body) {
        var row = manage(id, actor);
        var settings = Settings.parse(body, row);
        long server = (long) row.get("serverId");
        long channel = (long) row.get("channelId");
        if (settings.capacity() < (int) row.get("playerCount")) {
            throw ApiException.invalid("招募名额不能少于已入团玩家人数");
        }
        if (!Objects.equals(settings.ruleSystem(), row.get("ruleSystem")) && (is(row, "started")
                || db.find("SELECT 1 FROM campaign_play_sessions WHERE channel_id=? LIMIT 1", channel).isPresent()
                || db.find("""
                        SELECT 1 FROM public_campaign_applications WHERE campaign_id=? AND status IN ('PENDING','REVISION','APPROVED') LIMIT 1
                        """, id).isPresent())) {
            throw new ApiException(409, "已有报名或跑团场次，无法更改规则");
        }
        if (settings.requireCharacter() != is(row, "requireCharacter") && db.find("""
                SELECT 1 FROM public_campaign_applications WHERE campaign_id=? AND status IN ('PENDING','REVISION') LIMIT 1
                """, id).isPresent()) {
            throw new ApiException(409, "请先处理待审核或退回修改的申请，再更改报名方式");
        }
        db.update("""
                UPDATE public_campaigns SET description=?,schedule=?,format=?,beginner_friendly=?,capacity=?,
                  visibility=?,require_character=?,recruiting=? WHERE id=?
                """, settings.description(), settings.schedule(), settings.format(), settings.beginnerFriendly(),
                settings.capacity(), settings.visibility(), settings.requireCharacter(), settings.recruiting(), id);
        db.update("UPDATE servers SET name=? WHERE id=?", settings.title(), server);
        db.update("UPDATE channels SET name=?,private_channel=? WHERE id=?", settings.title(), !settings.audienceAllowed(), channel);
        db.update("UPDATE campaign_sessions SET rule_system=?,audience_allowed=? WHERE channel_id=?",
                settings.ruleSystem(), settings.audienceAllowed(), channel);
        if (!settings.audienceAllowed()) {
            for (var removed : db.rows("""
                    DELETE FROM members m WHERE m.server_id=? AND m.role='MEMBER' AND NOT EXISTS (
                        SELECT FROM campaign_participants p WHERE p.channel_id=? AND p.user_id=m.user_id AND p.status='PLAYER'
                    ) RETURNING m.user_id
                    """, server, channel)) {
                events.publishEvent(new Rooms.AccessChanged(server, (Long) removed.get("userId")));
            }
        }
        rooms.changed(server);
        events.publishEvent(new Tabletop.Changed(channel, true));
        return detail(id, actor);
    }

    @Transactional
    Map<String, Object> apply(long id, long actor, ApplicationInput input) {
        var row = locked(id, actor, actor);
        if (is(row, "canManage")) throw ApiException.forbidden();
        String status = (String) row.get("applicationStatus");
        if (status == null) {
            if (!is(row, "recruiting")) throw new ApiException(409, "招募已截止");
            requireSlot(row);
        } else if (!"REVISION".equals(status)) {
            throw new ApiException(409, "你已有报名记录");
        }
        Long character = input.characterId();
        if (character == null && is(row, "requireCharacter")) throw ApiException.invalid("请先选择要提交的人物卡");
        Map<String, Object> sheet = character == null ? Map.of() : db.find("""
                SELECT name,jsonb_build_object('system',system_key,'name',name,'data',sheet_data,
                    'characterId',id,'revision',revision)::text AS snapshot
                FROM character_sheets WHERE id=? AND owner_id=? AND system_key=?
                """, character, actor, row.get("ruleSystem"))
                .orElseThrow(() -> ApiException.invalid("请提交自己持有且符合本团规则的人物卡"));
        db.update("""
                INSERT INTO public_campaign_applications(campaign_id,user_id,status,note,character_name,character_snapshot)
                VALUES (?,?,'PENDING',?,?,?::jsonb)
                ON CONFLICT (campaign_id,user_id) DO UPDATE SET status='PENDING',note=excluded.note,
                  character_name=excluded.character_name,character_snapshot=excluded.character_snapshot,
                  feedback='',revision=public_campaign_applications.revision+1
                """, id, actor, optional(input.note(), 300, "报名留言"), sheet.get("name"), sheet.get("snapshot"));
        events.publishEvent(new Tabletop.Changed((long) row.get("channelId"), true));
        return detail(id, actor);
    }

    @Transactional
    Map<String, Object> withdraw(long id, long actor) {
        var row = locked(id, actor, actor);
        String status = (String) row.get("applicationStatus");
        if (status == null) return detail(id, actor);
        if (!"PENDING".equals(status) && !"REVISION".equals(status)) {
            throw new ApiException(409, "这份报名已处理，无法撤回");
        }
        // Keep the revision history monotonic if the same account applies again.
        db.update("""
                UPDATE public_campaign_applications SET status='WITHDRAWN',note='',character_name=NULL,
                    character_snapshot=NULL,feedback='',revision=revision+1 WHERE campaign_id=? AND user_id=?
                """, id, actor);
        events.publishEvent(new Tabletop.Changed((long) row.get("channelId"), true));
        return detail(id, actor);
    }

    @Transactional
    Map<String, Object> review(long id, long actor, long user, Review input) {
        var row = manage(id, actor, user);
        var app = db.one("SELECT status,revision FROM public_campaign_applications WHERE campaign_id=? AND user_id=?",
                id, user);
        if (!"PENDING".equals(app.get("status")) || !Objects.equals(input.revision(), app.get("revision"))) {
            throw new ApiException(409, "报名已更新，请刷新后重新审核");
        }
        String status = switch (choice(input.decision(), Set.of("APPROVE", "REJECT", "REVISE"), "审核操作")) {
            case "APPROVE" -> "APPROVED";
            case "REJECT" -> "REJECTED";
            default -> "REVISION";
        };
        String feedback = "REVISION".equals(status) ? Input.required(input.feedback(), 300, "退回说明")
                : optional(input.feedback(), 300, "审核反馈");
        if ("APPROVED".equals(status)) requireSlot(row);
        db.update("""
                UPDATE public_campaign_applications SET status=?,feedback=?,revision=revision+1
                WHERE campaign_id=? AND user_id=?
                """, status, feedback, id, user);
        if ("APPROVED".equals(status)) {
            long server = (long) row.get("serverId");
            admit(server, user);
            db.update("""
                    INSERT INTO campaign_participants(channel_id,server_id,user_id,status)
                    VALUES (?,?,?,'PLAYER') ON CONFLICT (channel_id,user_id) DO UPDATE SET status='PLAYER'
                    """, row.get("channelId"), server, user);
            rooms.changed(server);
        }
        events.publishEvent(new Tabletop.Changed((long) row.get("channelId"), true));
        return detail(id, actor);
    }

    @Transactional
    Map<String, Object> removePlayer(long id, long actor, long user) {
        var row = manage(id, actor, user);
        var application = db.one("SELECT status FROM public_campaign_applications WHERE campaign_id=? AND user_id=?", id, user);
        if ("REVOKED".equals(application.get("status"))) return detail(id, actor);
        if (!"APPROVED".equals(application.get("status"))) {
            throw new ApiException(409, "只能移除已入团的玩家");
        }
        long server = (long) row.get("serverId");
        // Membership owns the player seat and character bindings through cascading foreign keys.
        if (db.update("DELETE FROM members WHERE server_id=? AND user_id=? AND role='MEMBER'", server, user) != 1) {
            throw new ApiException(409, "成员身份已变更，请刷新后重试");
        }
        db.update("""
                UPDATE public_campaign_applications SET status='REVOKED',revision=revision+1
                WHERE campaign_id=? AND user_id=?
                """, id, user);
        events.publishEvent(new Rooms.AccessChanged(server, user));
        events.publishEvent(new Tabletop.Changed((long) row.get("channelId"), true));
        return detail(id, actor);
    }

    @Transactional
    Map<String, Object> invite(long id, long actor, Invitation input) {
        manage(id, actor);
        String name = Input.required(input.name(), 40, "受邀人的昵称");
        var targets = db.rows("SELECT id FROM users WHERE name=? AND NOT banned ORDER BY id LIMIT 2", name);
        if (targets.size() != 1) throw ApiException.invalid("未找到昵称唯一匹配的账号");
        long user = (long) targets.getFirst().get("id");
        if (user == actor) throw ApiException.invalid("主持人已经可以进入本团");
        db.update("INSERT INTO public_campaign_invitations(campaign_id,user_id) VALUES (?,?) ON CONFLICT DO NOTHING",
                id, user);
        return detail(id, actor);
    }

    @Transactional
    Map<String, Object> observe(long id, long actor) {
        var row = locked(id, actor, actor);
        if (is(row, "canEnter")) return detail(id, actor);
        if (!"PUBLIC".equals(row.get("visibility")) || !is(row, "audienceAllowed")
                || "REVOKED".equals(row.get("applicationStatus"))) throw ApiException.forbidden();
        long server = (long) row.get("serverId");
        admit(server, actor);
        rooms.changed(server);
        events.publishEvent(new Tabletop.Changed((long) row.get("channelId"), true));
        return detail(id, actor);
    }

    private void admit(long server, long user) {
        db.update("INSERT INTO members(server_id,user_id,role) VALUES (?,?,'MEMBER') ON CONFLICT DO NOTHING", server, user);
    }

    private static void requireSlot(Map<String, Object> row) {
        if ((int) row.get("playerCount") >= (int) row.get("capacity")) {
            throw new ApiException(409, "本团玩家名额已满");
        }
    }

    private static boolean is(Map<String, Object> row, String key) {
        return Boolean.TRUE.equals(row.get(key));
    }

    private static String optional(String text, int limit, String label) {
        return text == null || text.isBlank() ? "" : Input.required(text, limit, label);
    }

    private static String choice(String value, Set<String> choices, String label) {
        if (value == null || !choices.contains(value)) throw ApiException.invalid(label + "无效");
        return value;
    }

    private record Settings(String title, String description, String schedule, String format,
                            String ruleSystem, String visibility, int capacity, boolean beginnerFriendly,
                            boolean requireCharacter, boolean audienceAllowed, boolean recruiting) {
        static Settings parse(JsonNode body, Map<String, Object> current) {
            if (body == null || !body.isObject()) throw ApiException.invalid("请选择跑团设置");
            String title = Input.required(text(body, current, "title"), 60, "团名");
            String description = Input.required(text(body, current, "description"), 500, "招募说明");
            String schedule = Input.required(text(body, current, "schedule"), 60, "开团时间");
            String format = choice(text(body, current, "format"), FORMATS, "团型");
            String visibility = choice(text(body, current, "visibility"), VISIBILITIES, "公开范围");
            String rule = text(body, current, "ruleSystem");
            if (rule != null) choice(rule, RULES, "本团规则");
            var slots = body.get("capacity");
            if (slots != null && (!slots.isIntegralNumber() || !slots.canConvertToInt())) {
                throw ApiException.invalid("玩家人数须为 1 至 20 人");
            }
            int capacity = slots == null ? (int) current.getOrDefault("capacity", 4) : slots.intValue();
            if (capacity < 1 || capacity > 20) throw ApiException.invalid("玩家人数须为 1 至 20 人");
            boolean requireCharacter = flag(body, current, "requireCharacter", false);
            if (requireCharacter && rule == null) throw ApiException.invalid("交卡报名须指定人物卡规则");
            boolean audience = flag(body, current, "audienceAllowed", false) && "PUBLIC".equals(visibility);
            return new Settings(title, description, schedule, format, rule, visibility, capacity,
                    flag(body, current, "beginnerFriendly", false), requireCharacter, audience,
                    flag(body, current, "recruiting", true));
        }

        private static String text(JsonNode body, Map<String, Object> current, String key) {
            JsonNode field = body.get(key);
            if (field == null) return (String) current.get(key);
            if (field.isNull()) return null;
            if (!field.isTextual()) throw ApiException.invalid("跑团设置格式有误");
            return field.textValue();
        }

        private static boolean flag(JsonNode body, Map<String, Object> current, String key, boolean fallback) {
            var field = body.get(key);
            if (field == null) return (boolean) current.getOrDefault(key, fallback);
            if (!field.isBoolean()) throw ApiException.invalid("跑团设置格式有误");
            return field.booleanValue();
        }
    }
}

@RestController
@RequestMapping("/api/public-campaigns")
class PublicCampaignsController {
    private final PublicCampaigns campaigns;
    private final RedisState redis;

    PublicCampaignsController(PublicCampaigns campaigns, RedisState redis) {
        this.campaigns = campaigns;
        this.redis = redis;
    }

    @GetMapping
    List<Map<String, Object>> list(Accounts.Identity actor) {
        return campaigns.list(actor.id());
    }

    @PostMapping
    Map<String, Object> create(Accounts.Identity actor, @RequestBody JsonNode body) {
        redis.limit("server-create", Long.toString(actor.id()), 20, 3600);
        return campaigns.create(actor.id(), body);
    }

    @GetMapping("/{id}")
    Map<String, Object> detail(Accounts.Identity actor, @PathVariable long id) {
        return campaigns.detail(id, actor.id());
    }

    @PatchMapping("/{id}")
    Map<String, Object> update(Accounts.Identity actor, @PathVariable long id, @RequestBody JsonNode body) {
        return campaigns.update(id, actor.id(), body);
    }

    @PostMapping("/{id}/applications")
    Map<String, Object> apply(Accounts.Identity actor, @PathVariable long id, @RequestBody PublicCampaigns.ApplicationInput body) {
        return campaigns.apply(id, actor.id(), body);
    }

    @DeleteMapping("/{id}/applications")
    Map<String, Object> withdraw(Accounts.Identity actor, @PathVariable long id) {
        return campaigns.withdraw(id, actor.id());
    }

    @PutMapping("/{id}/applications/{user}")
    Map<String, Object> review(Accounts.Identity actor, @PathVariable long id, @PathVariable long user,
                               @RequestBody PublicCampaigns.Review body) {
        return campaigns.review(id, actor.id(), user, body);
    }

    @PostMapping("/{id}/invitations")
    Map<String, Object> invite(Accounts.Identity actor, @PathVariable long id, @RequestBody PublicCampaigns.Invitation body) {
        return campaigns.invite(id, actor.id(), body);
    }

    @DeleteMapping("/{id}/players/{user}")
    Map<String, Object> removePlayer(Accounts.Identity actor, @PathVariable long id, @PathVariable long user) {
        return campaigns.removePlayer(id, actor.id(), user);
    }

    @PostMapping("/{id}/observe")
    Map<String, Object> observe(Accounts.Identity actor, @PathVariable long id) {
        return campaigns.observe(id, actor.id());
    }
}
