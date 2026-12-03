package chat.tabletop;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.context.ApplicationEventPublisher;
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
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Service
class CampaignPlaySessions {
    private static final Set<String> COC = Set.of("hp_current", "mp_current", "san_current", "san_session_start", "san_day_start", "san_day_loss", "luck_current", "credit_rating_current", "armor_current", "movement_current", "cash_current", "ammo_current", "conditions");
    private static final List<String> NEW_COC_STATE = List.of("san_day_start", "san_day_loss", "credit_rating_current");
    private static final Set<String> DND = Set.of("hitPoints", "temporaryHitPoints", "remainingHitDice", "heroicInspiration", "deathSaveSuccesses", "deathSaveFailures", "exhaustion", "conditions", "pactSlotsRemaining", "spellSlots1Remaining", "spellSlots2Remaining", "spellSlots3Remaining", "spellSlots4Remaining", "spellSlots5Remaining", "spellSlots6Remaining", "spellSlots7Remaining", "spellSlots8Remaining", "spellSlots9Remaining");
    private static final String SESSION = "id,started_at,ended_at,2 AS coc_rules_version";
    private static final String CHARACTERS = """
            SELECT p.character_id,COALESCE(r.name,c.name) AS name,c.system_key AS system,p.revision,
                   CASE WHEN b.character_id IS NULL THEN p.active_for_checks ELSE b.character_id=p.character_id END AS active_for_checks,
                   p.state_values::text AS values,s.ended_at,
                   COALESCE(r.sheet_data,c.sheet_data)->>'cthulhu_mythos' AS mythos,
                   COALESCE(r.sheet_data,c.sheet_data)->>'con' AS constitution,
                   COALESCE(r.sheet_data,c.sheet_data)->>'siz' AS size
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
    private static final String STATE_CARD = """
            SELECT c.system_key AS system,COALESCE(r.sheet_data,c.sheet_data)->>'cthulhu_mythos' AS mythos,
                   COALESCE(r.sheet_data,c.sheet_data)->>'con' AS constitution,
                   COALESCE(r.sheet_data,c.sheet_data)->>'siz' AS size
            FROM character_sheets c
            LEFT JOIN campaign_sessions cs ON cs.channel_id=?
            LEFT JOIN campaign_character_bindings b ON b.channel_id=cs.channel_id AND b.user_id=c.owner_id
                AND b.system=cs.rule_system AND b.character_id=c.id
            LEFT JOIN character_sheet_revisions r ON r.character_id=b.character_id AND r.revision=b.revision
            WHERE c.id=? AND c.owner_id=?
            """;
    private final Database db;
    private final Campaigns campaigns;
    private final ObjectMapper json;
    private final ApplicationEventPublisher events;
    private final CampaignCocGrowth growth;

    CampaignPlaySessions(Database db, Campaigns campaigns, ObjectMapper json, ApplicationEventPublisher events) {
        this.db=db; this.campaigns=campaigns; this.json=json; this.events=events;
        this.growth = new CampaignCocGrowth(db);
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
        var room = scope(channel, actor, false, false);
        return db.rows("SELECT " + SESSION + """
                ,EXISTS (
                    SELECT 1 FROM campaign_play_characters p JOIN character_sheets c ON c.id=p.character_id
                    WHERE p.session_id=s.id AND c.system_key='COC7' AND (? OR p.owner_id=?)
                ) AS has_coc_characters
                FROM campaign_play_sessions s WHERE s.channel_id=? ORDER BY s.id DESC
                """, campaigns.canManage(room, actor), actor, channel);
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

    @Transactional(readOnly=true)
    Map<String,Object> previousState(long channel, long actor, long session, long character) {
        var scope = scope(channel, actor, false, false);
        db.one("SELECT id FROM campaign_play_sessions WHERE channel_id=? AND id=?", channel, session);
        var card = db.one(STATE_CARD, channel, character, actor);
        String system = (String) card.get("system");
        if (scope.get("ruleSystem") != null && !system.equals(scope.get("ruleSystem"))) {
            throw ApiException.invalid("请选择符合本团规则的角色卡");
        }
        return previousState(channel, actor, session, character, card);
    }

    private Map<String,Object> previousState(long channel, long actor, long session, long character, Map<String,Object> card) {
        String system = (String) card.get("system");
        long before = session;
        while (true) {
            var row = db.find("""
                    SELECT p.session_id,s.started_at,p.state_values::text AS values
                    FROM campaign_play_characters p JOIN campaign_play_sessions s ON s.id=p.session_id AND s.channel_id=p.channel_id
                    WHERE p.channel_id=? AND p.owner_id=? AND p.character_id=? AND p.session_id<?
                          AND s.ended_at IS NOT NULL AND p.state_values<>'{}'::jsonb
                    ORDER BY p.session_id DESC LIMIT 1
                    """, channel, actor, character, before).orElse(null);
            if (row == null) return null;
            var usable = json.createObjectNode();
            readValues((String) row.get("values")).properties().forEach(field -> {
                if (!field.getValue().isTextual() || field.getValue().textValue().isBlank()) return;
                try {
                    var validated = validateValues(system, json.createObjectNode().set(field.getKey(), field.getValue()));
                    usable.put(field.getKey(), validated.get(field.getKey()));
                } catch (ApiException invalid) {
                    // Earlier rows remain intact even if they have no usable values to inherit.
                }
            });
            if (!usable.isEmpty()) {
                if ("COC7".equals(system)) effectiveCocValues(usable, CocLimits.of(card));
                row.put("values", usable);
                return row;
            }
            before = (long) row.get("sessionId");
        }
    }

    @Transactional
    Map<String,Object> save(long channel, long actor, long session, long character, JsonNode input) {
        var scope=scope(channel, actor, true, false);
        var run = db.one("SELECT ended_at FROM campaign_play_sessions WHERE channel_id=? AND id=?", channel, session);
        if (run.get("endedAt") != null) throw ApiException.invalid("场次已结束，不能修改人物状态");
        var card = db.one(STATE_CARD, channel, character, actor);
        String system = (String) card.get("system");
        if (!"COC7".equals(system) && !"DND2024".equals(system)) throw ApiException.invalid("场次仅支持 COC7 和 DND2024 人物卡");
        if (scope.get("ruleSystem")!=null && !system.equals(scope.get("ruleSystem"))) throw ApiException.invalid("请选择符合本团规则的角色卡");
        Long binding=boundCharacter(channel,actor,scope);
        if (binding!=null && binding.longValue()!=character) throw ApiException.invalid("请使用本团已选定的出场角色更新场次状态");
        if (!input.isObject() || !input.path("revision").isIntegralNumber() || !input.path("revision").canConvertToInt() || input.path("revision").intValue()<0) throw ApiException.invalid("请提供有效的状态版本");
        int revision=input.path("revision").intValue();
        JsonNode provided = input.get("values");
        var cleared = new ArrayList<String>();
        if ("COC7".equals(system) && provided instanceof ObjectNode object) {
            var copy = object.deepCopy();
            for (String key : NEW_COC_STATE) {
                if (copy.path(key).isNull()) {
                    cleared.add(key);
                    copy.remove(key);
                }
            }
            provided = copy;
        }
        var next = validateValues(system, provided);
        String values;
        try {
            if ("COC7".equals(system)) {
                var limits = CocLimits.of(card);
                checkCocLimits(channel, actor, session, character, revision, next, limits);
                if (next.containsKey("san_day_start") && !next.containsKey("san_session_start")) {
                    next.put("san_session_start", Integer.toString(Math.min(Integer.parseInt(next.get("san_day_start")), limits.sanity())));
                }
                if (revision > 0) {
                    if (cleared.contains("san_day_start")) next.put("san_session_start", null);
                    cleared.forEach(key -> next.put(key, null));
                }
            }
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

    private record CocLimits(int sanity, Integer hitPoints) {
        static CocLimits of(Map<String,Object> card) {
            var con = CharacterChecks.cocCardNumber((String) card.get("constitution"), 1, 999);
            var siz = CharacterChecks.cocCardNumber((String) card.get("size"), 1, 999);
            return new CocLimits(CharacterChecks.cocSanityMaximum((String) card.get("mythos")),
                    con == null || siz == null ? null : (con + siz) / 10);
        }

        int maximum(String key) {
            return key.equals("hp_current") ? hitPoints == null ? Integer.MAX_VALUE : hitPoints : sanity;
        }
    }

    private void checkCocLimits(long channel, long actor, long session, long character, int revision,
                                Map<String, String> values, CocLimits limits) {
        var overLimit = List.of("hp_current", "san_current", "san_session_start").stream()
                .filter(key -> Integer.parseInt(values.getOrDefault(key, "0")) > limits.maximum(key)).toList();
        if (overLimit.isEmpty()) return;
        JsonNode previous = null;
        if (revision > 0) {
            var row = db.find("""
                    SELECT state_values::text AS values FROM campaign_play_characters
                    WHERE session_id=? AND channel_id=? AND character_id=? AND owner_id=? AND revision=?
                    """, session, channel, character, actor, revision)
                    .orElseThrow(() -> new ApiException(409, "人物状态已更新，请刷新后重试"));
            previous = readValues((String) row.get("values"));
        }
        for (String key : overLimit) {
            int maximum = limits.maximum(key);
            if (previous != null && Integer.valueOf(values.get(key))
                    .equals(CharacterChecks.cocCardNumber(previous.path(key).asText(), 0, Integer.MAX_VALUE))) continue;
            throw ApiException.invalid((key.equals("hp_current") ? "生命" : "理智") + "不能超过当前角色卡的上限 " + maximum);
        }
    }

    private static void effectiveCocValues(ObjectNode values, CocLimits limits) {
        Integer oldDay = CharacterChecks.cocCardNumber(values.path("san_session_start").asText(), 0, Integer.MAX_VALUE);
        Integer day = CharacterChecks.cocCardNumber(values.path("san_day_start").asText(), 0, 99);
        if (oldDay == null && day != null) values.put("san_session_start", Integer.toString(day));
        for (String key : List.of("hp_current", "san_current", "san_session_start")) {
            Integer value = CharacterChecks.cocCardNumber(values.path(key).asText(), 0, Integer.MAX_VALUE);
            if (value != null && value > limits.maximum(key)) values.put(key, Integer.toString(limits.maximum(key)));
        }
        if (day == null && oldDay != null) values.put("san_day_start", Integer.toString(Math.min(oldDay, 99)));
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
    void recordSuccess(long channel, long actor, CheckRoll roll, long message) {
        if (growth.recordSuccess(channel, actor, roll, message)) events.publishEvent(new Tabletop.Changed(channel));
    }

    @Transactional(readOnly=true)
    List<Map<String,Object>> skillMarks(long channel, long actor) {
        scope(channel, actor, false, false);
        return growth.playerMarks(channel, actor);
    }

    @Transactional(readOnly=true)
    List<CampaignCocGrowth.Investigator> keeperMarks(long channel, long actor, long session) {
        scope(channel, actor, false, true);
        return keeperMarks(channel, session);
    }

    private List<CampaignCocGrowth.Investigator> keeperMarks(long channel, long session) {
        var run = db.one("SELECT ended_at FROM campaign_play_sessions WHERE channel_id=? AND id=?", channel, session);
        var characters = db.rows("""
                SELECT p.character_id,c.name FROM campaign_play_characters p JOIN character_sheets c ON c.id=p.character_id
                WHERE p.channel_id=? AND p.session_id=? AND c.system_key='COC7' ORDER BY c.name,p.character_id
                """, channel, session);
        var contexts = new LinkedHashMap<Long,CharacterChecks.Context>();
        if (run.get("endedAt") == null) {
            for (var row : db.rows(CHECK_CONTEXT + " AND s.channel_id=? AND s.id=? AND c.system_key='COC7'", channel, session)) {
                contexts.put((Long) row.get("characterId"), decodeContext(row));
            }
        }
        return growth.keeperMarks(channel, session, characters, contexts);
    }

    @Transactional
    void correctMark(long channel, long actor, long session, long character, String skillKey, Boolean marked) {
        scope(channel, actor, true, true);
        String canonical = CharacterChecks.canonicalGrowthIdentity(skillKey);
        var skill = keeperMarks(channel, session).stream().filter(target -> target.characterId() == character)
                .flatMap(target -> target.skills().stream()).filter(item -> item.editable() && item.skillKey().equals(canonical)).findFirst()
                .orElseThrow(() -> ApiException.invalid("请选择该角色本场可裁定的成长技能"));
        growth.correct(channel, session, new CampaignCocGrowth.Correction(character, canonical, skill.skillLabel(), marked));
        events.publishEvent(new Tabletop.Changed(channel));
    }

    @Transactional
    void settleMarks(long channel, long actor, long session, long character, Instant through) {
        scope(channel, actor, true, true);
        var target = db.one("""
                SELECT clock_timestamp() AS now FROM campaign_play_characters p JOIN character_sheets c ON c.id=p.character_id
                WHERE p.channel_id=? AND p.session_id=? AND p.character_id=? AND c.system_key='COC7'
                """, channel, session, character);
        if (through.isAfter((Instant) target.get("now"))) throw ApiException.invalid("成长结算时间超出当前范围");
        growth.settle(channel, session, character, through);
        events.publishEvent(new Tabletop.Changed(channel));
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
            long max=List.of("san_current", "san_session_start", "san_day_start", "luck_current", "credit_rating_current").contains(key)
                    ? 99 : key.startsWith("deathSave") ? 3 : key.equals("exhaustion") ? 6 : Integer.MAX_VALUE;
            try {
                if (!value.matches("[0-9]+") || Long.parseLong(value)>max) throw new NumberFormatException();
            } catch (NumberFormatException error) { throw ApiException.invalid("场次资源须为有效范围内的非负整数："+key); }
            field.setValue(value);
        }
        return values;
    }

    private Map<String,Object> decode(Map<String,Object> row) {
        var values = readValues((String) row.get("values"));
        if (row.remove("endedAt") == null && "COC7".equals(row.get("system"))) effectiveCocValues(values, CocLimits.of(row));
        for (String key : List.of("mythos", "constitution", "size")) row.remove(key);
        row.put("values", values);
        return row;
    }

    private ObjectNode readValues(String raw) {
        try { return (ObjectNode) json.readTree(raw); }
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
    @GetMapping("/{session}/skill-marks")
    List<CampaignCocGrowth.Investigator> keeperMarks(Accounts.Identity actor, @PathVariable long channel, @PathVariable long session) {
        return sessions.keeperMarks(channel, actor.id(), session);
    }
    @PutMapping("/{session}/skill-marks")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void correctMark(Accounts.Identity actor, @PathVariable long channel, @PathVariable long session, @RequestBody JsonNode input) {
        var marked = input.path("marked");
        if (!marked.isBoolean() && !marked.isNull()) throw ApiException.invalid("请选择勾选、取消或恢复自动记录");
        String key = Input.required(input.path("skillKey").textValue(), 4_100, "成长技能");
        sessions.correctMark(channel, actor.id(), session, growthCharacter(input), key, marked.isNull() ? null : marked.booleanValue());
    }
    @PostMapping("/{session}/skill-marks/settle")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void settleMarks(Accounts.Identity actor, @PathVariable long channel, @PathVariable long session, @RequestBody JsonNode input) {
        String through = input.path("through").textValue();
        if (through == null) throw ApiException.invalid("请先读取待成长标记再结算");
        try {
            sessions.settleMarks(channel, actor.id(), session, growthCharacter(input), Instant.parse(through));
        } catch (DateTimeParseException error) {
            throw ApiException.invalid("请先读取待成长标记再结算");
        }
    }
    private static long growthCharacter(JsonNode input) {
        var character = input.path("characterId");
        if (!character.isIntegralNumber() || !character.canConvertToLong() || character.longValue() <= 0) {
            throw ApiException.invalid("请选择有效的调查员");
        }
        return character.longValue();
    }
    @PatchMapping("/{session}")
    Map<String,Object> close(Accounts.Identity actor,@PathVariable long channel,@PathVariable long session) { return sessions.close(channel,actor.id(),session); }
    @GetMapping("/{session}/characters")
    List<Map<String,Object>> characters(Accounts.Identity actor,@PathVariable long channel,@PathVariable long session) { return sessions.characters(channel,actor.id(),session); }
    @GetMapping("/{session}/characters/{character}/previous-state")
    Map<String,Object> previousState(Accounts.Identity actor, @PathVariable long channel, @PathVariable long session,
                                     @PathVariable long character) {
        return sessions.previousState(channel, actor.id(), session, character);
    }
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
