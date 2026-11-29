package chat.tabletop;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@Service
class CampaignPlaySessions {
    private static final Set<String> COC = Set.of("hp_current", "mp_current", "san_current", "san_session_start", "luck_current", "armor_current", "movement_current", "cash_current", "ammo_current", "conditions");
    private static final List<String> COC_SANITY = List.of("san_current", "san_session_start");
    private static final Set<String> DND = Set.of("hitPoints", "temporaryHitPoints", "remainingHitDice", "heroicInspiration", "deathSaveSuccesses", "deathSaveFailures", "exhaustion", "conditions", "pactSlotsRemaining", "spellSlots1Remaining", "spellSlots2Remaining", "spellSlots3Remaining", "spellSlots4Remaining", "spellSlots5Remaining", "spellSlots6Remaining", "spellSlots7Remaining", "spellSlots8Remaining", "spellSlots9Remaining");
    private static final String SESSION = "id,started_at,ended_at";
    private static final String CHARACTERS = """
            SELECT p.character_id,COALESCE(r.name,c.name) AS name,c.system_key AS system,p.revision,
                   CASE WHEN b.character_id IS NULL THEN p.active_for_checks ELSE b.character_id=p.character_id END AS active_for_checks,
                   p.state_values::text AS values
            FROM campaign_play_characters p JOIN character_sheets c ON c.id=p.character_id AND c.owner_id=p.owner_id
            JOIN campaign_play_sessions s ON p.session_id=s.id JOIN campaign_sessions cs ON cs.channel_id=p.channel_id
            LEFT JOIN campaign_character_bindings b ON s.ended_at IS NULL AND b.channel_id=p.channel_id AND b.user_id=p.owner_id AND b.system=cs.rule_system
            LEFT JOIN character_sheet_revisions r ON r.character_id=p.character_id AND r.character_id=b.character_id AND r.revision=b.revision
            """;
    private static final String CHECK_CONTEXT = """
            SELECT s.id AS session_id,p.character_id,s.ended_at,COALESCE(r.name,c.name) AS name,c.system_key AS system,
                   COALESCE(r.revision,c.revision) AS card_revision,COALESCE(r.sheet_data,c.sheet_data)::text AS data,
                   p.revision AS state_revision,p.state_values::text AS values
            FROM campaign_play_sessions s
            JOIN campaign_play_characters p ON p.session_id=s.id AND p.channel_id=s.channel_id
            JOIN character_sheets c ON c.id=p.character_id AND c.owner_id=p.owner_id
            JOIN campaign_sessions cs ON cs.channel_id=s.channel_id
            LEFT JOIN campaign_character_bindings b ON b.channel_id=s.channel_id AND b.user_id=p.owner_id AND b.system=cs.rule_system
            LEFT JOIN character_sheet_revisions r ON r.character_id=b.character_id AND r.revision=b.revision
            WHERE (cs.rule_system IS NULL OR cs.rule_system=c.system_key) AND (b.character_id IS NULL OR b.character_id=p.character_id)
            """;
    private final Database db;
    private final Campaigns campaigns;
    private final ObjectMapper json;
    private final ApplicationEventPublisher events;

    CampaignPlaySessions(Database db, Campaigns campaigns, ObjectMapper json, ApplicationEventPublisher events) {
        this.db=db; this.campaigns=campaigns; this.json=json; this.events=events;
    }

    private Map<String,Object> scope(long channel, long actor, boolean lock, boolean manager) {
        var scope = campaigns.scope(channel, actor, lock, true);
        if (!campaigns.canManage(scope, actor) && (manager || db.find("SELECT user_id FROM campaign_participants WHERE channel_id=? AND user_id=? AND status='PLAYER'", channel, actor).isEmpty())) {
            throw ApiException.forbidden();
        }
        return scope;
    }

    @Transactional(readOnly=true)
    List<Map<String,Object>> list(long channel, long actor) {
        scope(channel, actor, false, false);
        return db.rows("SELECT " + SESSION + " FROM campaign_play_sessions WHERE channel_id=? ORDER BY id DESC", channel);
    }

    @Transactional
    Map<String,Object> start(long channel, long actor) {
        var scope = scope(channel, actor, true, true);
        // Returning the open session also makes retries safe while the campaign is paused.
        var active = db.find("SELECT " + SESSION + " FROM campaign_play_sessions WHERE channel_id=? AND ended_at IS NULL", channel);
        if (active.isPresent()) return active.get();
        if (!Boolean.TRUE.equals(scope.get("started"))) throw ApiException.invalid("请先开始跑团再创建场次");
        var result = db.one("INSERT INTO campaign_play_sessions(channel_id) VALUES (?) RETURNING " + SESSION, channel);
        events.publishEvent(new Tabletop.Changed(channel));
        return result;
    }

    @Transactional
    Map<String,Object> close(long channel, long actor, long session) {
        scope(channel, actor, true, true);
        db.one("SELECT id FROM campaign_play_sessions WHERE channel_id=? AND id=?", channel, session);
        if (db.update("UPDATE campaign_play_sessions SET ended_at=clock_timestamp() WHERE channel_id=? AND id=? AND ended_at IS NULL", channel, session)>0) {
            events.publishEvent(new Tabletop.Changed(channel));
        }
        return db.one("SELECT " + SESSION + " FROM campaign_play_sessions WHERE channel_id=? AND id=?", channel, session);
    }

    @Transactional(readOnly=true)
    List<Map<String,Object>> characters(long channel, long actor, long session) {
        scope(channel, actor, false, false);
        db.one("SELECT id FROM campaign_play_sessions WHERE channel_id=? AND id=?", channel, session);
        return db.rows(CHARACTERS+" WHERE p.channel_id=? AND p.session_id=? AND p.owner_id=? ORDER BY p.character_id", channel, session, actor).stream().map(this::decode).toList();
    }

    @Transactional
    Map<String,Object> save(long channel, long actor, long session, long character, JsonNode input) {
        var scope=scope(channel, actor, true, false);
        var run = db.one("SELECT ended_at FROM campaign_play_sessions WHERE channel_id=? AND id=?", channel, session);
        if (run.get("endedAt") != null) throw ApiException.invalid("场次已结束，不能修改人物状态");
        var card = db.one("""
                SELECT c.system_key AS system,COALESCE(r.sheet_data,c.sheet_data)->>'cthulhu_mythos' AS mythos
                FROM character_sheets c
                LEFT JOIN campaign_sessions cs ON cs.channel_id=?
                LEFT JOIN campaign_character_bindings b ON b.channel_id=cs.channel_id AND b.user_id=c.owner_id
                    AND b.system=cs.rule_system AND b.character_id=c.id
                LEFT JOIN character_sheet_revisions r ON r.character_id=b.character_id AND r.revision=b.revision
                WHERE c.id=? AND c.owner_id=?
                """, channel, character, actor);
        String system = (String) card.get("system");
        if (!"COC7".equals(system) && !"DND2024".equals(system)) throw ApiException.invalid("场次仅支持 COC7 和 DND2024 人物卡");
        if (scope.get("ruleSystem")!=null && !system.equals(scope.get("ruleSystem"))) throw ApiException.invalid("请选择符合本团规则的角色卡");
        Long binding=boundCharacter(channel,actor,scope);
        if (binding!=null && binding.longValue()!=character) throw ApiException.invalid("请使用本团已选定的出场角色更新场次状态");
        if (!input.isObject() || !input.path("revision").isIntegralNumber() || !input.path("revision").canConvertToInt() || input.path("revision").intValue()<0) throw ApiException.invalid("请提供有效的状态版本");
        int revision=input.path("revision").intValue();
        var next = validateValues(system, input.get("values"));
        String values;
        try {
            if ("COC7".equals(system)) checkSanitySave(channel, actor, session, character, revision, next,
                    CharacterChecks.cocSanityMaximum((String) card.get("mythos")));
            values=json.writeValueAsString(next);
        }
        catch (JsonProcessingException error) { throw new IllegalStateException(error); }
        int changed;
        if (revision==0) {
            changed=db.update("INSERT INTO campaign_play_characters(session_id,channel_id,character_id,owner_id,state_values) VALUES (?,?,?,?,?::jsonb) ON CONFLICT (session_id,character_id) DO NOTHING", session, channel, character, actor, values);
        } else {
            changed=db.update("UPDATE campaign_play_characters SET state_values=?::jsonb,revision=revision+1 WHERE session_id=? AND channel_id=? AND character_id=? AND owner_id=? AND revision=?", values, session, channel, character, actor, revision);
        }
        if (changed==0) throw new ApiException(409,"人物状态已更新，请刷新后重试");
        if (binding!=null) CampaignCharacterBindings.syncActive(db,channel,actor,character);
        return decode(db.one(CHARACTERS+" WHERE p.session_id=? AND p.channel_id=? AND p.character_id=? AND p.owner_id=?", session, channel, character, actor));
    }

    private void checkSanitySave(long channel, long actor, long session, long character, int revision,
                                 Map<String, String> values, int maximum) throws JsonProcessingException {
        var overLimit = COC_SANITY.stream().filter(key -> Integer.parseInt(values.getOrDefault(key, "0")) > maximum).toList();
        if (overLimit.isEmpty()) return;
        if (revision > 0) {
            var row = db.find("""
                    SELECT state_values::text AS values FROM campaign_play_characters
                    WHERE session_id=? AND channel_id=? AND character_id=? AND owner_id=? AND revision=?
                    """, session, channel, character, actor, revision)
                    .orElseThrow(() -> new ApiException(409, "人物状态已更新，请刷新后重试"));
            var previous = json.readTree((String) row.get("values"));
            if (overLimit.stream().allMatch(key -> Integer.valueOf(values.get(key))
                    .equals(CharacterChecks.cocCardNumber(previous.path(key).asText(), 0, 99)))) return;
        }
        throw ApiException.invalid("理智不能超过当前角色卡的上限 " + maximum);
    }

    @Transactional(readOnly=true)
    CharacterChecks.Preview checkPreview(long channel, long actor, long session, long character) {
        return CharacterChecks.preview(checkContext(channel, actor, session, character));
    }

    // Sends already hold the same server lock as session edits and role changes.
    CharacterChecks.Context checkContext(long channel, long actor, long session, long character) {
        scope(channel, actor, false, false);
        var row = db.one(CHECK_CONTEXT + " AND s.channel_id=? AND s.id=? AND p.character_id=? AND p.owner_id=?",
                channel, session, character, actor);
        if (row.get("endedAt") != null) throw ApiException.invalid("场次已结束，不能使用角色检定");
        return decodeContext(row);
    }

    private Long boundCharacter(long channel,long actor,Map<String,Object> scope) {
        if (scope.get("ruleSystem")==null) return null;
        return db.find("SELECT character_id FROM campaign_character_bindings WHERE channel_id=? AND user_id=? AND system=?",
                channel,actor,scope.get("ruleSystem")).map(row -> (Long)row.get("characterId")).orElse(null);
    }

    @Transactional
    void selectCharacter(long channel, long actor, long session, Long character) {
        var scope = scope(channel, actor, true, false);
        var run = db.one("SELECT ended_at FROM campaign_play_sessions WHERE channel_id=? AND id=?", channel, session);
        if (run.get("endedAt") != null) throw ApiException.invalid("场次已结束，不能选择检定角色");
        Long bound=boundCharacter(channel,actor,scope);
        if (bound!=null && !bound.equals(character)) throw ApiException.invalid("更换出场角色须由主持审核");
        if (character != null) {
            String system = (String) scope.get("ruleSystem");
            if (system == null) throw ApiException.invalid("请先在团务中指定跑团规则");
            db.find("""
                    SELECT p.character_id FROM campaign_play_characters p JOIN character_sheets c ON c.id=p.character_id
                    WHERE p.session_id=? AND p.channel_id=? AND p.owner_id=? AND p.character_id=? AND c.system_key=?
                    """, session, channel, actor, character, system)
                    .orElseThrow(() -> ApiException.invalid("请选择符合本团规则且已保存本场状态的角色卡"));
            if (bound==null) {
                db.update("""
                        INSERT INTO campaign_character_bindings(channel_id,user_id,server_id,system,character_id,revision)
                        SELECT ?,?,?,system_key,id,revision FROM character_sheets WHERE id=? AND owner_id=?
                        """,channel,actor,scope.get("serverId"),character,actor);
                events.publishEvent(new Tabletop.Changed(channel));
            }
        }
        db.update("""
                UPDATE campaign_play_characters SET active_for_checks=false
                WHERE session_id=? AND channel_id=? AND owner_id=? AND active_for_checks
                """, session, channel, actor);
        if (character != null) {
            db.update("""
                    UPDATE campaign_play_characters SET active_for_checks=true
                    WHERE session_id=? AND channel_id=? AND owner_id=? AND character_id=?
                    """, session, channel, actor, character);
        }
    }

    RuleDice rollNamed(long channel, long actor, String expression) {
        return rollNamedLinked(channel, actor, expression).result().dice();
    }

    record CheckRoll(long sessionId, long characterId, CharacterChecks.Resolved result) {}

    CheckRoll rollCharacter(long channel, long actor, long session, long character, CharacterChecks.Request request) {
        return new CheckRoll(session, character, CharacterChecks.rollResolved(checkContext(channel, actor, session, character), request));
    }

    CheckRoll rollNamedLinked(long channel, long actor, String expression) {
        var scope = scope(channel, actor, false, false);
        String system = (String) scope.get("ruleSystem");
        if (system == null) throw ApiException.invalid("请先在团务中指定 CoC 或 D&D 规则");
        var row = db.find(CHECK_CONTEXT + """
                AND s.channel_id=? AND s.ended_at IS NULL AND p.owner_id=? AND (b.character_id=p.character_id OR p.active_for_checks) AND c.system_key=?
                """, channel, actor, system)
                .orElseThrow(() -> ApiException.invalid("请在当前场次选择已保存本场状态的检定角色"));
        return new CheckRoll((long) row.get("sessionId"), (long) row.get("characterId"),
                CharacterChecks.rollNamedResolved(decodeContext(row), expression));
    }

    // Called after message insertion within the send transaction and its server lock.
    // A failed roll never touches existing marks; retries/repeated successes use unique keys.
    void recordSuccess(long channel, long actor, CheckRoll roll, long message) {
        if (roll == null || !"cocSkill".equals(roll.result().check().kind())
                || roll.result().bonusDice() > 0 || Set.of("credit_rating", "cthulhu_mythos").contains(roll.result().check().id())
                || roll.result().dice().outcome() == null || !roll.result().dice().outcome().endsWith("检定通过")) return;
        var check = roll.result().check();
        String skillKey = growthKey(check);
        db.update("""
                INSERT INTO campaign_coc_skill_marks(channel_id,character_id,owner_id,skill_key,skill_label)
                VALUES (?,?,?,?,?) ON CONFLICT (channel_id,character_id,skill_key) DO NOTHING
                """, channel, roll.characterId(), actor, skillKey, check.label());
        db.update("""
                INSERT INTO campaign_coc_skill_mark_sources(channel_id,character_id,skill_key,session_id,message_id)
                VALUES (?,?,?,?,?) ON CONFLICT (channel_id,character_id,skill_key,session_id) DO NOTHING
                """, channel, roll.characterId(), skillKey, roll.sessionId(), message);
        events.publishEvent(new Tabletop.Changed(channel));
    }

    static String growthKey(CharacterChecks.Check check) {
        // Legacy free-text rows have ordinal IDs; retain identity if those lines move.
        if (check.id().matches("extra[0-9]+"))
            return "legacy:" + check.label().replaceAll("(?U)\\s+", " ").strip().toLowerCase(java.util.Locale.ROOT);
        if (CocSkillRules.FIREARM_SLOTS.contains(check.id())) {
            int start = check.label().indexOf('（');
            if (start >= 0 && check.label().endsWith("）")
                    && CocSkillRules.isRifle(check.id(), check.label().substring(start + 1, check.label().length() - 1))) return CocSkillRules.RIFLE;
        }
        return check.id();
    }

    @Transactional(readOnly=true)
    List<Map<String,Object>> skillMarks(long channel, long actor) {
        scope(channel, actor, false, false);
        var rows = db.rows("""
                SELECT m.character_id,c.name,m.skill_key,m.skill_label,m.marked_at,
                       p.session_id,p.message_id,p.marked_at AS source_marked_at,s.started_at,s.ended_at
                FROM campaign_coc_skill_marks m
                JOIN character_sheets c ON c.id=m.character_id AND c.owner_id=m.owner_id
                LEFT JOIN campaign_coc_skill_mark_sources p
                  ON p.channel_id=m.channel_id AND p.character_id=m.character_id AND p.skill_key=m.skill_key
                LEFT JOIN campaign_play_sessions s ON s.id=p.session_id AND s.channel_id=p.channel_id
                WHERE m.channel_id=? AND m.owner_id=?
                ORDER BY m.character_id,m.marked_at,m.skill_key,p.session_id
                """, channel, actor);
        var marks = new LinkedHashMap<List<Object>,Map<String,Object>>();
        for (var row : rows) {
            String savedKey = (String) row.get("skillKey");
            String label = (String) row.get("skillLabel");
            String skillKey = growthKey(new CharacterChecks.Check(savedKey, label, "cocSkill", 0));
            var key = List.of(row.get("characterId"), skillKey);
            var mark = marks.computeIfAbsent(key, ignored -> {
                var entry = new LinkedHashMap<String,Object>();
                for (String field : List.of("characterId", "name", "skillLabel", "markedAt")) entry.put(field, row.get(field));
                entry.put("skillKey", skillKey);
                entry.put("sources", new java.util.ArrayList<Map<String,Object>>());
                return entry;
            });
            if (row.get("sessionId") != null) {
                var source = new LinkedHashMap<String,Object>();
                for (String field : List.of("sessionId", "messageId", "sourceMarkedAt", "startedAt", "endedAt")) source.put(field, row.get(field));
                @SuppressWarnings("unchecked") var sources = (List<Map<String,Object>>) mark.get("sources");
                if (sources.stream().noneMatch(existing -> existing.get("sessionId").equals(source.get("sessionId")))) sources.add(source);
            }
        }
        return List.copyOf(marks.values());
    }

    private CharacterChecks.Context decodeContext(Map<String,Object> row) {
        try {
            return new CharacterChecks.Context((String) row.get("name"), (String) row.get("system"),
                    (int) row.get("cardRevision"), (int) row.get("stateRevision"),
                    json.readTree((String) row.get("data")), json.readTree((String) row.get("values")));
        } catch (JsonProcessingException error) {
            throw new IllegalStateException(error);
        }
    }

    static Set<String> runtimeKeys(String system) {
        return "COC7".equals(system) ? COC : "DND2024".equals(system) ? DND : Set.of();
    }

    static Map<String,String> validateValues(String system, JsonNode input) {
        if (input==null || !input.isObject()) throw ApiException.invalid("请提供场次人物状态");
        var values=PersonalCharacters.validateData(input);
        for (var field: values.entrySet()) {
            String key=field.getKey();
            String value=field.getValue().trim();
            if (!runtimeKeys(system).contains(key)) throw ApiException.invalid("无效的场次状态字段："+key);
            if (key.equals("conditions") || key.equals("remainingHitDice")) continue;
            if (key.equals("cash_current")) {
                if (!value.matches("[0-9]+(?:\\.[0-9]{1,2})?")) throw ApiException.invalid("当前现金须为非负金额，最多两位小数");
                var amount = new java.math.BigDecimal(value);
                if (amount.compareTo(java.math.BigDecimal.valueOf(Integer.MAX_VALUE)) > 0) throw ApiException.invalid("当前现金超出允许范围");
                field.setValue(amount.stripTrailingZeros().toPlainString());
                continue;
            }
            if (key.equals("heroicInspiration")) {
                if (!value.equals("yes") && !value.equals("no")) throw ApiException.invalid("英雄激励须为 yes 或 no");
                field.setValue(value);
                continue;
            }
            long max=key.startsWith("san_") || key.equals("luck_current") ? 99 : key.startsWith("deathSave") ? 3 : key.equals("exhaustion") ? 6 : Integer.MAX_VALUE;
            try {
                if (!value.matches("[0-9]+") || Long.parseLong(value)>max) throw new NumberFormatException();
            } catch (NumberFormatException error) { throw ApiException.invalid("场次资源须为有效范围内的非负整数："+key); }
            field.setValue(value);
        }
        return values;
    }

    private Map<String,Object> decode(Map<String,Object> row) {
        try { row.put("values", json.readTree((String)row.get("values"))); return row; }
        catch (JsonProcessingException error) { throw new IllegalStateException(error); }
    }
}

@RestController
@RequestMapping("/api/channels/{channel}/campaign/play-sessions")
class CampaignPlaySessionsController {
    private final CampaignPlaySessions sessions;
    CampaignPlaySessionsController(CampaignPlaySessions sessions) { this.sessions=sessions; }
    @GetMapping
    List<Map<String,Object>> list(Accounts.Identity actor,@PathVariable long channel) { return sessions.list(channel,actor.id()); }
    @PostMapping
    Map<String,Object> start(Accounts.Identity actor,@PathVariable long channel) { return sessions.start(channel,actor.id()); }
    @GetMapping("/skill-marks")
    List<Map<String,Object>> skillMarks(Accounts.Identity actor, @PathVariable long channel) { return sessions.skillMarks(channel,actor.id()); }
    @PatchMapping("/{session}")
    Map<String,Object> close(Accounts.Identity actor,@PathVariable long channel,@PathVariable long session) { return sessions.close(channel,actor.id(),session); }
    @GetMapping("/{session}/characters")
    List<Map<String,Object>> characters(Accounts.Identity actor,@PathVariable long channel,@PathVariable long session) { return sessions.characters(channel,actor.id(),session); }
    @GetMapping("/{session}/characters/{character}/checks")
    CharacterChecks.Preview checks(Accounts.Identity actor, @PathVariable long channel, @PathVariable long session,
                                   @PathVariable long character) {
        return sessions.checkPreview(channel, actor.id(), session, character);
    }
    @PutMapping("/{session}/active-character")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void selectCharacter(Accounts.Identity actor, @PathVariable long channel, @PathVariable long session,
                         @RequestBody JsonNode input) {
        var character = input.path("characterId");
        if (!character.isNull() && (!character.isIntegralNumber() || !character.canConvertToLong() || character.longValue() <= 0)) {
            throw ApiException.invalid("请选择有效的检定角色");
        }
        sessions.selectCharacter(channel, actor.id(), session, character.isNull() ? null : character.longValue());
    }

    @PutMapping("/{session}/characters/{character}")
    Map<String,Object> save(Accounts.Identity actor,@PathVariable long channel,@PathVariable long session,@PathVariable long character,@RequestBody JsonNode input) { return sessions.save(channel,actor.id(),session,character,input); }
}
