package chat.tabletop;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

final class CampaignCocGrowth {
    private static final Set<String> NO_GROWTH = Set.of("credit_rating", "cthulhu_mythos");
    private static final Pattern LEGACY_ROLL_DETAIL = Pattern.compile(" · 技能 [0-9]{1,3} · (?:常规|困难|极难)$");
    private static final String SOURCE_ROWS = """
            WITH room AS (SELECT ?::bigint AS channel_id,?::bigint AS owner_id),
            sources AS (
                SELECT m.channel_id,m.character_id,m.skill_key,m.skill_label,
                       p.session_id,p.message_id,COALESCE(p.marked_at,m.marked_at) AS marked_at,
                       d.dice_check_name AS recorded_check,
                       ROW_NUMBER() OVER (PARTITION BY m.channel_id,m.character_id,m.skill_key ORDER BY p.marked_at,p.session_id) AS source_ordinal,
                       'old' AS origin,true AS marked
                FROM campaign_coc_skill_marks m JOIN room r ON r.channel_id=m.channel_id
                LEFT JOIN campaign_coc_skill_mark_sources p
                  ON p.channel_id=m.channel_id AND p.character_id=m.character_id AND p.skill_key=m.skill_key
                LEFT JOIN messages d ON d.id=p.message_id AND d.channel_id=m.channel_id AND d.author_id=m.owner_id
                WHERE r.owner_id IS NULL OR m.owner_id=r.owner_id
                UNION ALL
                SELECT p.channel_id,p.character_id,p.skill_key,p.skill_label,p.session_id,p.message_id,p.marked_at,
                       NULL,NULL,'roll',NOT p.opposed
                FROM campaign_coc_growth_rolls p JOIN room r ON r.channel_id=p.channel_id
                UNION ALL
                SELECT p.channel_id,p.character_id,p.skill_key,p.skill_label,p.session_id,NULL,p.decided_at,
                       NULL,NULL,'decision',p.marked
                FROM campaign_coc_growth_decisions p JOIN room r ON r.channel_id=p.channel_id
            )
            SELECT m.character_id,c.name,m.skill_key,m.skill_label,m.session_id,m.message_id,m.marked_at,
                   m.recorded_check,m.source_ordinal,m.origin,m.marked,s.started_at,s.ended_at,
                   NOT EXISTS (
                       SELECT 1 FROM campaign_coc_growth_cutoffs f
                       WHERE f.channel_id=m.channel_id AND f.character_id=m.character_id
                             AND (m.session_id IS NULL OR f.session_id>=m.session_id)
                             AND f.settled_through>=m.marked_at
                   ) AS unsettled
            FROM sources m JOIN room r ON r.channel_id=m.channel_id
            JOIN character_sheets c ON c.id=m.character_id AND (r.owner_id IS NULL OR c.owner_id=r.owner_id)
            LEFT JOIN campaign_play_sessions s ON s.id=m.session_id AND s.channel_id=m.channel_id
            ORDER BY m.marked_at,m.character_id,m.skill_key,m.origin,m.message_id
            """;

    record Skill(String skillKey, String skillLabel, boolean marked, boolean adjudicated, boolean pending, boolean editable) {}
    record Investigator(long characterId, String name, List<Skill> skills, Instant settleThrough) {}
    record Correction(long characterId, String skillKey, String skillLabel, Boolean marked) {}
    private record MarkKey(long characterId, String skillKey) {}
    private record Identity(String key, String label) {}

    private static final class Source {
        final Long sessionId;
        final Object startedAt;
        final Object endedAt;
        Long messageId;
        Instant time;
        boolean automatic;
        Instant pendingAutomaticAt;
        Boolean decision;
        Instant pendingDecisionAt;

        Source(Map<String,Object> row) {
            sessionId = (Long) row.get("sessionId");
            startedAt = row.get("startedAt");
            endedAt = row.get("endedAt");
            time = (Instant) row.get("markedAt");
        }

        void add(Map<String,Object> row) {
            boolean marked = Boolean.TRUE.equals(row.get("marked"));
            Instant rowTime = (Instant) row.get("markedAt");
            Instant pendingAt = marked && Boolean.TRUE.equals(row.get("unsettled")) ? rowTime : null;
            if ("decision".equals(row.get("origin"))) {
                decision = marked;
                pendingDecisionAt = pendingAt;
            } else {
                var message = (Long) row.get("messageId");
                boolean firstAutomatic = marked && !automatic;
                boolean firstLinkedMessage = marked == automatic && messageId == null && message != null;
                if (firstAutomatic || firstLinkedMessage) {
                    messageId = message;
                    time = rowTime;
                }
                automatic |= marked;
                pendingAutomaticAt = later(pendingAutomaticAt, pendingAt);
            }
        }

        boolean marked() { return decision == null ? automatic : decision; }
        Instant pendingAt() {
            return Boolean.FALSE.equals(decision) ? null : later(pendingAutomaticAt, pendingDecisionAt);
        }

        Map<String,Object> response() {
            var data = new LinkedHashMap<String,Object>();
            data.put("sessionId", sessionId);
            data.put("messageId", messageId);
            data.put("sourceMarkedAt", time);
            data.put("startedAt", startedAt);
            data.put("endedAt", endedAt);
            data.put("marked", marked());
            data.put("adjudicated", decision != null);
            data.put("settled", marked() && pendingAt() == null);
            return data;
        }
    }

    private static final class Mark {
        final MarkKey key;
        final String name;
        final String label;
        final Instant markedAt;
        final Map<Long,Source> sources = new LinkedHashMap<>();

        Mark(MarkKey key, String label, Map<String,Object> row) {
            this.key = key;
            this.label = label;
            name = (String) row.get("name");
            markedAt = (Instant) row.get("markedAt");
        }

        boolean pending() { return sources.values().stream().anyMatch(source -> source.pendingAt() != null); }

        Instant pendingThrough(long session) {
            Instant through = null;
            for (var source : sources.values()) {
                if (source.sessionId == null || source.sessionId <= session) through = later(through, source.pendingAt());
            }
            return through;
        }

        Skill skill(long session, boolean editable) {
            var source = sources.get(session);
            return new Skill(key.skillKey(), label, source != null && source.marked(),
                    source != null && source.decision != null, pendingThrough(session) != null, editable);
        }

        Map<String,Object> response() {
            return Map.of("characterId", key.characterId(), "name", name, "skillKey", key.skillKey(), "skillLabel", label,
                    "markedAt", markedAt, "marked", pending(), "sources", sources.values().stream()
                            .filter(s -> s.sessionId != null).map(Source::response).toList());
        }
    }

    private final Database db;

    CampaignCocGrowth(Database db) { this.db = db; }

    static boolean eligibleSkill(CharacterChecks.Check check) {
        return "cocSkill".equals(check.kind()) && !NO_GROWTH.contains(check.id());
    }

    boolean recordSuccess(long channel, long owner, CampaignPlaySessions.CheckRoll roll, long message) {
        if (roll == null || !eligibleSkill(roll.result().check()) || roll.result().bonusDice() > 0 || !roll.result().succeeded()) return false;
        String key = roll.result().growthIdentity();
        String label = roll.result().check().label();
        if (!roll.result().opposed()) {
            // These rows remain readable by replicas still serving the previous API.
            db.update("""
                    INSERT INTO campaign_coc_skill_marks(channel_id,character_id,owner_id,skill_key,skill_label)
                    VALUES (?,?,?,?,?) ON CONFLICT (channel_id,character_id,skill_key) DO NOTHING
                    """, channel, roll.characterId(), owner, key, label);
            db.update("""
                    INSERT INTO campaign_coc_skill_mark_sources(channel_id,character_id,skill_key,session_id,message_id)
                    VALUES (?,?,?,?,?) ON CONFLICT (channel_id,character_id,skill_key,session_id) DO NOTHING
                    """, channel, roll.characterId(), key, roll.sessionId(), message);
        }
        return db.update("""
                INSERT INTO campaign_coc_growth_rolls(channel_id,session_id,character_id,skill_key,skill_label,message_id,opposed)
                VALUES (?,?,?,?,?,?,?) ON CONFLICT (message_id) DO NOTHING
                """, channel, roll.sessionId(), roll.characterId(), key, label, message, roll.result().opposed()) > 0;
    }

    List<Map<String,Object>> playerMarks(long channel, long actor) {
        return readMarks(channel, actor).values().stream()
                .filter(mark -> mark.sources.values().stream().anyMatch(source -> source.automatic || source.decision != null))
                .map(Mark::response).toList();
    }

    List<Investigator> keeperMarks(long channel, long session, List<Map<String,Object>> characters,
                                   Map<Long,CharacterChecks.Context> contexts) {
        var all = readMarks(channel, null);
        var investigators = new ArrayList<Investigator>();
        for (var row : characters) {
            long character = (long) row.get("characterId");
            var skills = new LinkedHashMap<String,Skill>();
            Instant through = null;
            for (var mark : all.values()) {
                if (mark.key.characterId() != character) continue;
                Instant pending = mark.pendingThrough(session);
                boolean inScene = mark.sources.containsKey(session);
                if (inScene || pending != null) skills.put(mark.key.skillKey(), mark.skill(session, inScene));
                through = later(through, pending);
            }
            var context = contexts.get(character);
            if (context != null) for (var check : CharacterChecks.preview(context).checks()) {
                if (!eligibleSkill(check)) continue;
                String key = CharacterChecks.growthIdentity(context, check);
                var existing = all.get(new MarkKey(character, key));
                skills.put(key, existing == null ? new Skill(key, check.label(), false, false, false, true)
                        : existing.skill(session, true));
            }
            investigators.add(new Investigator(character, (String) row.get("name"), List.copyOf(skills.values()), through));
        }
        return investigators;
    }

    void correct(long channel, long session, Correction correction) {
        var matching = db.rows("""
                SELECT skill_key,marked FROM campaign_coc_growth_decisions
                WHERE channel_id=? AND session_id=? AND character_id=? ORDER BY decided_at DESC,skill_key DESC
                """, channel, session, correction.characterId()).stream()
                .filter(row -> correction.skillKey().equals(CharacterChecks.canonicalGrowthIdentity((String) row.get("skillKey"))))
                .toList();
        if (correction.marked() == null) {
            for (var decision : matching) {
                db.update("""
                        DELETE FROM campaign_coc_growth_decisions WHERE channel_id=? AND session_id=? AND character_id=? AND skill_key=?
                        """, channel, session, correction.characterId(), decision.get("skillKey"));
            }
        } else {
            if (!matching.isEmpty() && correction.marked().equals(matching.getFirst().get("marked"))) return;
            boolean supersedesAlias = !matching.isEmpty() && !correction.skillKey().equals(matching.getFirst().get("skillKey"));
            db.update("""
                    INSERT INTO campaign_coc_growth_decisions(channel_id,session_id,character_id,skill_key,skill_label,marked)
                    VALUES (?,?,?,?,?,?) ON CONFLICT (channel_id,session_id,character_id,skill_key)
                    DO UPDATE SET marked=EXCLUDED.marked,decided_at=clock_timestamp()
                    WHERE campaign_coc_growth_decisions.marked IS DISTINCT FROM EXCLUDED.marked OR ?
                    """, channel, session, correction.characterId(), correction.skillKey(), correction.skillLabel(), correction.marked(), supersedesAlias);
        }
    }

    void settle(long channel, long session, long character, Instant through) {
        db.update("""
                INSERT INTO campaign_coc_growth_cutoffs(channel_id,character_id,session_id,settled_through)
                VALUES (?,?,?,?::timestamptz) ON CONFLICT (channel_id,character_id,session_id)
                DO UPDATE SET settled_through=EXCLUDED.settled_through
                WHERE campaign_coc_growth_cutoffs.settled_through<EXCLUDED.settled_through
                """, channel, character, session, through.toString());
    }

    private Map<MarkKey,Mark> readMarks(long channel, Long actor) {
        var marks = new LinkedHashMap<MarkKey,Mark>();
        for (var row : db.rows(SOURCE_ROWS, channel, actor)) {
            var identity = identity(row);
            var key = new MarkKey((long) row.get("characterId"), identity.key());
            var mark = marks.computeIfAbsent(key, ignored -> new Mark(key, identity.label(), row));
            mark.sources.computeIfAbsent((Long) row.get("sessionId"), ignored -> new Source(row)).add(row);
        }
        return marks;
    }

    private static Instant later(Instant first, Instant second) {
        if (first == null) return second;
        return second == null || first.isAfter(second) ? first : second;
    }

    private static Identity identity(Map<String,Object> row) {
        String key = (String) row.get("skillKey");
        String label = (String) row.get("skillLabel");
        if (!"old".equals(row.get("origin")) || key.startsWith("legacy:") || key.contains(":")) {
            return new Identity(key.startsWith("legacy:") ? CharacterChecks.growthIdentity(key, label)
                    : CharacterChecks.canonicalGrowthIdentity(key), label);
        }
        if (!CharacterChecks.cocSkillNeedsSpecialty(key) && !key.startsWith("custom") && !key.matches("extra[0-9]+")) {
            return new Identity(key, label);
        }
        String recorded = historicalLabel(key, (String) row.get("recordedCheck"));
        if (recorded != null && !truncatedSpecialty(key, recorded)) {
            return new Identity(CharacterChecks.growthIdentity(key, recorded), recorded);
        }
        if (recorded == null && !truncatedSpecialty(key, label)
                && (row.get("sessionId") == null || Objects.equals(row.get("sourceOrdinal"), 1L))) {
            return new Identity(CharacterChecks.growthIdentity(key, label), label);
        }
        // The first roll's label may describe a different specialty than this source.
        return new Identity("historical:" + key + ":" + row.get("sessionId"), label + "（旧来源）");
    }

    private static String historicalLabel(String key, String rollLabel) {
        if (rollLabel == null) return null;
        String separator = " · ";
        var detail = LEGACY_ROLL_DETAIL.matcher(rollLabel);
        if (!detail.find()) return null;
        String recorded = rollLabel.substring(0, detail.start());
        int first = recorded.indexOf(separator);
        if (first < 0) return null;
        if (CharacterChecks.cocSkillNeedsSpecialty(key)) {
            String prefix = separator + CharacterChecks.cocSkillLabel(key) + "（";
            int start = recorded.indexOf(prefix);
            if (start >= 0 && start == recorded.lastIndexOf(prefix) && recorded.endsWith("）")) {
                return recorded.substring(start + separator.length());
            }
            if ("language_own".equals(key) && recorded.endsWith(separator + "母语")) return "母语";
            return null;
        }
        return first == recorded.lastIndexOf(separator) ? recorded.substring(first + separator.length()) : null;
    }

    private static boolean truncatedSpecialty(String key, String label) {
        String prefix = CharacterChecks.cocSkillLabel(key) + "（";
        return CharacterChecks.cocSkillNeedsSpecialty(key) && label.startsWith(prefix) && label.endsWith("）")
                && label.codePointCount(prefix.length(), label.length() - 1) >= 60;
    }
}
