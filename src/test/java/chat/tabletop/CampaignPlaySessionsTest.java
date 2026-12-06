package chat.tabletop;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class CampaignPlaySessionsTest {
    private final ObjectMapper json=new ObjectMapper();

    @Test void validatesSystemSpecificResourcesAndBoundedIntegers() throws Exception {
        assertEquals(Map.of("san_current","99","conditions","  note  "),CampaignPlaySessions.validateValues("COC7",json.readTree("{\"san_current\":\"99\",\"conditions\":\"  note  \"}")));
        for (String value:List.of("-1","1.5","","100","99999999999999999999999")) {
            invalid(() -> CampaignPlaySessions.validateValues("COC7",json.createObjectNode().put("san_current",value)));
        }
        invalid(() -> CampaignPlaySessions.validateValues("COC7",json.createObjectNode().put("hitPoints","1")));
        invalid(() -> CampaignPlaySessions.validateValues("DND2024",json.createObjectNode().put("deathSaveFailures","4")));
        invalid(() -> CampaignPlaySessions.validateValues("DND2024",json.createObjectNode().put("exhaustion","7")));
        invalid(() -> CampaignPlaySessions.validateValues("DND2024",json.createObjectNode().put("heroicInspiration","true")));
        assertDoesNotThrow(() -> CampaignPlaySessions.validateValues("DND2024",json.createObjectNode().put("heroicInspiration","yes").put("remainingHitDice","2d8 + 1d10").put("spellSlots9Remaining","0")));
    }

    @Test void pausedCampaignRetainsOpenSessionButCannotStartAnother() {
        var db=new SessionDatabase();
        var campaigns=new AccessCampaigns();
        var events=new ArrayList<Object>();
        var service=new CampaignPlaySessions(db,campaigns,json,events::add);
        assertEquals(7L,service.start(3,9).get("id"));
        assertTrue(events.isEmpty());
        db.active=false;
        invalid(() -> service.start(3,9));
        assertTrue(events.isEmpty());
        campaigns.started=true;
        assertEquals(7L,service.start(3,9).get("id"));
        assertEquals(1,events.size());
        assertTrue(campaigns.locked);
    }

    @Test void spectatorsAndNonManagersCannotStartSessions() {
        var db=new SessionDatabase();
        var access=new AccessCampaigns();
        access.manager=false;
        var service=new CampaignPlaySessions(db,access,json,event -> {});
        assertEquals(403,assertThrows(ApiException.class,() -> service.list(3,9)).status);
        db.player=true;
        assertDoesNotThrow(() -> service.list(3,9));
        assertEquals(403,assertThrows(ApiException.class,() -> service.start(3,9)).status);
    }

    @Test void closedOrWrongChannelSessionsAndWrongOwnerCardsCannotBeWritten() {
        var db=new SessionDatabase();
        var service=new CampaignPlaySessions(db,new AccessCampaigns(),json,event -> {});
        var body=json.createObjectNode().put("revision",0).set("values",json.createObjectNode().put("hp_current","3"));
        db.closed=true;
        invalid(() -> service.save(3,9,7,42,body));
        db.closed=false;
        db.missingRun=true;
        assertEquals(404,assertThrows(ApiException.class,() -> service.save(3,9,8,42,body)).status);
        assertArrayEquals(new Object[]{3L,8L},db.lastArgs);
        db.missingRun=false;
        db.missingCard=true;
        assertEquals(404,assertThrows(ApiException.class,() -> service.save(3,9,7,43,body)).status);
        assertArrayEquals(new Object[]{3L,43L,9L},db.lastArgs);
        assertEquals(0,db.writes);
    }

    @Test void optimisticWritesAreScopedAndNeverBroadcastPrivateValues() {
        var db=new SessionDatabase();
        var events=new ArrayList<Object>();
        var service=new CampaignPlaySessions(db,new AccessCampaigns(),json,events::add);
        var body=json.createObjectNode().put("revision",0).set("values",json.createObjectNode().put("hp_current","3"));
        db.writeResult=0;
        assertEquals(409,assertThrows(ApiException.class,() -> service.save(3,9,7,42,body)).status);
        assertArrayEquals(new Object[]{7L,3L,42L,9L,"{\"hp_current\":\"3\"}"},db.lastArgs);
        ((com.fasterxml.jackson.databind.node.ObjectNode)body).put("revision",2);
        db.writeResult=1;
        assertEquals(42L,service.save(3,9,7,42,body).get("characterId"));
        assertTrue(db.lastSql.contains("p.channel_id=?"));
        assertArrayEquals(new Object[]{7L,3L,42L,9L},db.lastArgs);
        assertTrue(events.isEmpty());
    }

    @Test void boundPlayersCannotSwitchOrClearThroughLegacySessionWrites() {
        var db=new SessionDatabase();
        db.bound=42L;
        var access=new AccessCampaigns();
        access.rule="COC7";
        var service=new CampaignPlaySessions(db,access,json,event -> {});
        invalid(() -> service.selectCharacter(3,9,7,43L));
        invalid(() -> service.selectCharacter(3,9,7,null));
        var body=json.createObjectNode().put("revision",0).set("values",json.createObjectNode().put("hp_current","3"));
        invalid(() -> service.save(3,9,7,43,body));
        assertEquals(0,db.writes);
    }

    @Test void limitsNewSanityValuesWithoutDiscardingUnchangedLegacyState() {
        var db = new SessionDatabase();
        db.mythos = "20";
        db.previousState = "{\"san_current\":\"90\",\"san_session_start\":\"91\"}";
        var service = new CampaignPlaySessions(db,new AccessCampaigns(),json,event -> {});
        var body = json.createObjectNode().put("revision",0);
        var values = body.putObject("values").put("san_current","90").put("san_session_start","91");
        invalid(() -> service.save(3,9,7,42,body));
        body.put("revision",2);
        assertDoesNotThrow(() -> service.save(3,9,7,42,body));
        values.put("san_current","89");
        invalid(() -> service.save(3,9,7,42,body));
        values.put("san_current","79");
        assertDoesNotThrow(() -> service.save(3,9,7,42,body));
    }

    @Test void tracksAnExistingGameDayAndAllowsExtraMagicAndStoryCredit() {
        var db = new SessionDatabase();
        db.constitution = "55";
        db.size = "45";
        db.mythos = "20";
        var service = new CampaignPlaySessions(db,new AccessCampaigns(),json,event -> {});
        var body = json.createObjectNode().put("revision",0);
        var values = body.putObject("values").put("hp_current","11").put("mp_current","35").put("san_current","77")
                .put("san_day_start","90").put("san_day_loss","18").put("credit_rating_current","95");
        invalid(() -> service.save(3,9,7,42,body));
        values.put("hp_current","10");
        assertDoesNotThrow(() -> service.save(3,9,7,42,body));
        values.put("credit_rating_current","100");
        invalid(() -> service.save(3,9,7,42,body));
    }

    @Test void campaignManagementDoesNotGrantCharacterApprovalOrLockAuthority() {
        var db=new SessionDatabase();
        var service=new CampaignCharacterBindings(db,new AccessCampaigns(),event -> {},json);
        assertEquals(403,assertThrows(ApiException.class,() -> service.lock(3,9,10,new CampaignCharacterBindings.Locks(true,true))).status);
        assertEquals(403,assertThrows(ApiException.class,() -> service.decide(3,9,12,new CampaignCharacterBindings.Decision(true))).status);
        assertEquals(403,assertThrows(ApiException.class,() -> service.choose(3,9,10,true,new CampaignCharacterBindings.Selection(42L,1,null,null,null))).status);
        assertEquals(0,db.writes);
    }

    @Test void changeProposalMustMatchSourceSeenByPlayer() {
        var db=new SessionDatabase();
        db.player=true;
        db.bound=42L;
        var access=new AccessCampaigns();
        access.rule="COC7";
        var service=new CampaignCharacterBindings(db,access,event -> {},json);
        var stale=new CampaignCharacterBindings.Selection(43L,1,"申请换角",42L,2);
        assertEquals(409,assertThrows(ApiException.class,() -> service.choose(3,9,9,false,stale)).status);
        assertEquals(0,db.writes);
    }

    private static void invalid(org.junit.jupiter.api.function.Executable action) {
        assertEquals(400,assertThrows(ApiException.class,action).status);
    }
    private static class AccessCampaigns extends Campaigns {
        boolean manager=true,started=false,locked=false;
        String rule;
        AccessCampaigns() { super(null,null,null,null); }
        @Override Map<String,Object> scope(long channel,long actor,boolean lock,boolean requireView) {
            assertTrue(requireView); locked=lock;
            return rule==null ? Map.of("started",started) : Map.of("started",started,"ruleSystem",rule);
        }
        @Override boolean canManage(Map<String,Object> scope,long actor) { return manager; }
    }
    private static class SessionDatabase extends Database {
        boolean active=true,player=false,closed=false,missingRun=false,missingCard=false;
        Long bound;
        String mythos, previousState, constitution, size;
        int writes=0,writeResult=1;
        Object[] lastArgs;
        String lastSql;
        SessionDatabase() { super(null); }
        @Override Optional<Map<String,Object>> find(String sql,Object... args) {
            lastArgs=args; lastSql=sql;
            if (sql.contains("campaign_participants")) return player ? Optional.of(Map.of("userId",9L)) : Optional.empty();
            if (sql.contains("FROM campaign_character_bindings")) return Optional.ofNullable(bound).map(id -> Map.of("characterId",id,"revision",1));
            if (sql.contains("SELECT state_values")) return Optional.ofNullable(previousState).map(state -> Map.of("values",state));
            if (sql.contains("ORDER BY p.session_id DESC LIMIT 1")) return Optional.empty();
            return active ? Optional.of(Map.of("id",7L)) : Optional.empty();
        }
        @Override List<Map<String,Object>> rows(String sql,Object... args) { return List.of(); }
        @Override Map<String,Object> one(String sql,Object... args) {
            lastArgs=args; lastSql=sql;
            if (sql.startsWith("SELECT ended_at")) {
                if (missingRun) throw ApiException.missing();
                var row=new LinkedHashMap<String,Object>(); row.put("endedAt",closed ? Instant.now() : null); return row;
            }
            if (sql.startsWith("SELECT c.system_key")) {
                if (missingCard) throw ApiException.missing();
                var card = new LinkedHashMap<String,Object>();
                card.put("system","COC7");
                card.put("mythos",mythos);
                card.put("constitution",constitution);
                card.put("size",size);
                return card;
            }
            if (sql.contains("JOIN character_sheets")) return new LinkedHashMap<>(Map.of("characterId",42L,"values","{\"hp_current\":\"3\"}"));
            return Map.of("id",7L);
        }
        @Override int update(String sql,Object... args) { writes++;lastSql=sql;lastArgs=args;return writeResult; }
    }
}
