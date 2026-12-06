package chat.tabletop;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CampaignSkillMarksTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void sceneResourcesAcceptOnlyBoundedIntegersAndStayOutOfCardFields() {
        var values = json.createObjectNode().put("armor_current","2").put("movement_current","7")
                .put("cash_current","80").put("ammo_current","11");
        assertEquals(Map.of("armor_current","2","movement_current","7","cash_current","80","ammo_current","11"),
                CampaignPlaySessions.validateValues("COC7",values));
        for (String key : List.of("armor_current","movement_current","cash_current","ammo_current")) {
            assertThrows(ApiException.class, () -> CampaignPlaySessions.validateValues("COC7",json.createObjectNode().put(key,"-1")));
            assertThrows(ApiException.class, () -> CampaignPlaySessions.validateValues("COC7",json.createObjectNode().put(key,"2147483648")));
        }
        for (String cardKey : List.of("armor_base","movement_base","cash","ammo_initial")) {
            assertFalse(CampaignPlaySessions.runtimeKeys("COC7").contains(cardKey));
        }
        assertEquals("80.25",CampaignPlaySessions.validateValues("COC7",json.createObjectNode().put("cash_current","80.25")).get("cash_current"));
        for (String cash : List.of("-1.25","80.251","NaN","1e2","2147483647.01","$80")) {
            assertThrows(ApiException.class, () -> CampaignPlaySessions.validateValues("COC7",json.createObjectNode().put("cash_current",cash)));
        }
    }

    @Test void successfulSkillsDeduplicateWithinCampaignAndKeepEachSessionSource() {
        var db = new MarkDatabase();
        var events = new ArrayList<Object>();
        var service = new CampaignPlaySessions(db, new AccessCampaigns(), json, events::add);
        var success = check(7, 42, "spot_hidden", "侦查", "cocSkill", "coc 50 hard", 1);
        service.recordSuccess(3, 9, success, 101);
        service.recordSuccess(3, 9, success, 102);
        service.recordSuccess(3, 9, check(8, 42, "spot_hidden", "侦查", "cocSkill", "coc 50 hard", 1), 103);
        service.recordSuccess(4, 9, success, 104);
        service.recordSuccess(3, 9, check(7, 43, "spot_hidden", "侦查", "cocSkill", "coc 50 hard", 1), 105);
        assertEquals(3, db.marks.size(), "campaign and character both isolate pending marks");
        assertEquals(4, db.sources.size());
        assertEquals(101L, db.sources.get(List.of(3L,42L,"spot_hidden",7L)), "a retry keeps the original source");
        var marks = service.skillMarks(3, 9);
        assertArrayEquals(new Object[]{3L,9L}, db.lastReadArgs);
        assertEquals(2, marks.size());
        assertEquals(2, ((List<?>) marks.getFirst().get("sources")).size());
        assertTrue(db.writeSql.stream().allMatch(sql -> sql.startsWith("INSERT INTO campaign_coc_")));
        assertTrue(events.stream().allMatch(event -> event instanceof Tabletop.Changed));
    }

    @Test void failuresUnmetDifficultyAndNonSkillRollsNeverClearOrCreateMarks() {
        var db = new MarkDatabase();
        var service = new CampaignPlaySessions(db, new AccessCampaigns(), json, event -> {});
        service.recordSuccess(3, 9, check(7,42,"spot_hidden","侦查","cocSkill","coc 50 regular",1),101);
        int writes = db.writeSql.size();
        service.recordSuccess(3, 9, check(7,42,"spot_hidden","侦查","cocSkill","coc 50 regular",9),102);
        service.recordSuccess(3, 9, check(7,42,"spot_hidden","侦查","cocSkill","coc 50 hard",3),103);
        service.recordSuccess(3, 9, check(7,42,"dex","敏捷","cocAbility","coc 50 regular",1),104);
        service.recordSuccess(3, 9, check(7,42,"luck_current","幸运","percentile","coc 50 regular",1),105);
        service.recordSuccess(3, 9, check(7,42,"perception","察觉","skill","dnd check 10 5",1),106);
        service.recordSuccess(3, 9, null, 107);
        assertEquals(writes, db.writeSql.size());
        assertEquals(1, db.marks.size());
    }

    @Test void legacySkillIdentitySurvivesReorderingAndCustomIdsStayDistinct() {
        assertEquals(CharacterChecks.growthIdentity("extra0","  Mechanical   Repair "),
                CharacterChecks.growthIdentity("extra8","mechanical repair"));
        assertNotEquals(CharacterChecks.growthIdentity("customa","科学"), CharacterChecks.growthIdentity("customb","科学"));
    }

    @Test void successfulBonusDiceCreditAndMythosDoNotMarkGrowth() {
        var db = new MarkDatabase();
        var service = new CampaignPlaySessions(db, new AccessCampaigns(), json, event -> {});
        service.recordSuccess(3, 9, check(7,42,"spot_hidden","侦查","cocSkill","coc 50 regular +1",1),101);
        service.recordSuccess(3, 9, check(7,42,"credit_rating","信用评级","cocSkill","coc 50 regular",1),102);
        service.recordSuccess(3, 9, check(7,42,"cthulhu_mythos","克苏鲁神话","cocSkill","coc 50 regular",1),103);
        assertTrue(db.marks.isEmpty());
        service.recordSuccess(3, 9, check(7,42,"spot_hidden","侦查","cocSkill","coc 50 regular -1",1),104);
        assertEquals(1, db.marks.size());
    }

    @Test void historicalRifleMarksCoalesceAndKeepTheirOriginalSources() {
        var db = new MarkDatabase();
        var service = new CampaignPlaySessions(db, new AccessCampaigns(), json, event -> {});
        db.marks.put(List.of(3L,42L,"firearms_other_two"), Map.of("channelId",3L,"characterId",42L,"ownerId",9L,
                "skillKey","firearms_other_two","skillLabel","射击②（步槍）"));
        db.sources.put(List.of(3L,42L,"firearms_other_two",7L),101L);
        service.recordSuccess(3, 9, check(8,42,"firearms_rifle_shotgun","射击：步枪 / 霰弹枪","cocSkill","coc 50 regular",1),102);
        var marks = service.skillMarks(3, 9);
        assertEquals(1, marks.size());
        assertEquals("firearms_rifle_shotgun", marks.getFirst().get("skillKey"));
        assertEquals(List.of(101L, 102L), ((List<?>) marks.getFirst().get("sources")).stream()
                .map(row -> ((Map<?, ?>) row).get("messageId")).toList());
    }

    @Test void ordinaryNamedMessageAndDedicatedCheckPersistMarksAfterMessageInsertion() {
        for (boolean dedicated : List.of(false, true)) {
            var db = new MarkDatabase();
            var linked = check(7,42,"spot_hidden","侦查","cocSkill","coc 50 hard",1);
            var sessions = new CampaignPlaySessions(db, null, json, event -> {}) {
                @Override CheckRoll rollNamedLinked(long channel, long actor, String expression) {
                    assertEquals("侦查 hard",expression); return linked;
                }
                @Override CheckRoll rollCharacter(long channel,long actor,long session,long character,CharacterChecks.Request request) {
                    assertEquals(7,session); assertEquals(42,character); return linked;
                }
                @Override void recordSuccess(long channel,long actor,CheckRoll roll,long message) {
                    assertTrue(db.messageInserted, "mark persistence follows the successful message insert");
                    super.recordSuccess(channel,actor,roll,message);
                }
            };
            var permissions = new Permissions(null) {
                @Override Map<String,Object> lockChannel(long channel,long user,String permission) {
                    assertEquals(Permissions.SEND_MESSAGES,permission); return Map.of("kind","TABLETOP");
                }
            };
            var messages = new Messages(db, permissions, event -> {}, sessions);
            if (dedicated) messages.sendCharacterCheck(3,9,7,42,new CharacterChecks.Request(1,1,"spot_hidden",null,"hard",0,null,null));
            else messages.send(3,9,"/roll 侦查 hard",null);
            assertEquals(1,db.marks.size());
            assertEquals(101L,db.sources.get(List.of(3L,42L,"spot_hidden",7L)));
            assertTrue(db.messageInserted);
        }
    }

    @Test void unlinkedNumericRollsRemainOrdinaryMessages() {
        var db = new MarkDatabase();
        var sessions = new CampaignPlaySessions(db,null,json,event -> {});
        var permissions = new Permissions(null) {
            @Override Map<String,Object> lockChannel(long channel,long user,String permission) { return Map.of("kind","TABLETOP"); }
        };
        new Messages(db,permissions,event -> {},sessions).send(3,9,"/roll coc 999",null);
        assertTrue(db.messageInserted);
        assertTrue(db.marks.isEmpty());
    }

    private static CampaignPlaySessions.CheckRoll check(long session,long character,String id,String label,String kind,String formula,int face) {
        RuleDice dice = BuiltinRolls.parse(formula,size -> face);
        int bonus = formula.startsWith("coc ") ? Integer.parseInt(dice.formula().substring(dice.formula().lastIndexOf(' ') + 1)) : 0;
        return new CampaignPlaySessions.CheckRoll(session,character,new CharacterChecks.Resolved(
                dice,new CharacterChecks.Check(id,label,kind,50),bonus));
    }

    private static class AccessCampaigns extends Campaigns {
        AccessCampaigns() { super(null,null,null,null); }
        @Override Map<String,Object> scope(long channel,long actor,boolean lock,boolean requireView) { return Map.of(); }
        @Override boolean canManage(Map<String,Object> scope,long actor) { return true; }
    }

    private static class MarkDatabase extends Database {
        final Map<List<Object>,Map<String,Object>> marks = new LinkedHashMap<>();
        final Map<List<Object>,Long> sources = new LinkedHashMap<>();
        final List<String> writeSql = new ArrayList<>();
        Object[] lastReadArgs;
        boolean messageInserted;
        MarkDatabase() { super(null); }
        @Override int update(String sql,Object... args) {
            writeSql.add(sql);
            if (sql.contains("INSERT INTO campaign_coc_skill_marks(")) {
                var key = List.of(args[0],args[1],args[3]);
                return marks.putIfAbsent(key,Map.of("channelId",args[0],"characterId",args[1],"ownerId",args[2],
                        "skillKey",args[3],"skillLabel",args[4])) == null ? 1 : 0;
            }
            if (sql.contains("INSERT INTO campaign_coc_skill_mark_sources(")) {
                var key = List.of(args[0],args[1],args[2],args[3]);
                return sources.putIfAbsent(key,(long)args[4]) == null ? 1 : 0;
            }
            if (sql.contains("INSERT INTO campaign_coc_growth_rolls(")) return 1;
            fail(sql); return 0;
        }
        @Override Map<String,Object> one(String sql,Object... args) {
            if (sql.contains("INSERT INTO messages")) { messageInserted=true; return Map.of("id",101L); }
            if (sql.contains("FROM messages m")) return Map.of("id",101L);
            fail(sql); return Map.of();
        }
        @Override List<Map<String,Object>> rows(String sql,Object... args) {
            lastReadArgs=args;
            assertTrue(sql.contains("WHERE r.owner_id IS NULL OR m.owner_id=r.owner_id"));
            var rows = new ArrayList<Map<String,Object>>();
            for (var mark : marks.values()) {
                if (!mark.get("channelId").equals(args[0]) || !mark.get("ownerId").equals(args[1])) continue;
                long ordinal = 0;
                for (var source : sources.entrySet()) {
                    var key=source.getKey();
                    if (!key.subList(0,3).equals(List.of(mark.get("channelId"),mark.get("characterId"),mark.get("skillKey")))) continue;
                    var row = new LinkedHashMap<>(mark);
                    row.put("name","角色"); row.put("markedAt",Instant.EPOCH); row.put("sessionId",key.get(3));
                    row.put("messageId",source.getValue()); row.put("sourceOrdinal",++ordinal);
                    row.put("origin","old"); row.put("marked",true); row.put("unsettled",true);
                    row.put("startedAt",Instant.EPOCH); row.put("endedAt",null); rows.add(row);
                }
            }
            return rows;
        }
    }
}
