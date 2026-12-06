package chat.tabletop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class CampaignCocRulesIntegrationTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    @EnabledIfEnvironmentVariable(named = "TRPG_TEST_POSTGRES_URL", matches = ".+")
    void upgradesExistingStateAndGrowthSourcesAndAppliesCoCRulesAcrossScenes() {
        var source = new PGSimpleDataSource();
        source.setURL(System.getenv("TRPG_TEST_POSTGRES_URL"));
        source.setPassword(System.getenv("TRPG_TEST_POSTGRES_PASSWORD"));
        String schema = "test_coc_rules_" + UUID.randomUUID().toString().replace("-", "");
        source.setCurrentSchema(schema);
        var jdbc = new JdbcTemplate(source);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        var db = new Database(jdbc);
        jdbc.execute("CREATE SCHEMA " + schema);
        try {
            var migration = Flyway.configure().dataSource(source).defaultSchema(schema)
                    .configuration(Map.of("flyway.postgresql.transactional.lock", "false"));
            migration.target("31").load().migrate();
            var fixture = tx.execute(status -> seed(db));
            migration.target(MigrationVersion.LATEST).load().migrate();
            tx.executeWithoutResult(status -> verify(db, fixture));
        } finally {
            jdbc.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private record Fixture(long host, long player, long other, long channel, long neighboringChannel,
                           long character, long alternate, long opponent, long first, long second, long third) {}

    private Fixture seed(Database db) {
        long host = user(db, "host"), player = user(db, "player"), other = user(db, "other");
        long server = id(db, "INSERT INTO servers(name,owner_id) VALUES ('Campaigns',?) RETURNING id", host);
        db.update("INSERT INTO members(server_id,user_id,role) VALUES (?,?,'OWNER'),(?,?,'MEMBER'),(?,?,'MEMBER')",
                server, host, server, player, server, other);
        long channel = room(db, server, "Our campaign", player, other);
        long neighboring = room(db, server, "Other campaign", player, other);
        long character = card(db, player, "Detective", """
                {"con":"60","siz":"60","pow":"65","edu":"60","cthulhu_mythos":"0","credit_rating":"30",
                 "science":"70","science_specialty":"化学","science_two":"62","science_two_specialty":"物理学"}
                """);
        long alternate = card(db, player, "Librarian", "{}");
        long opponent = card(db, other, "Historian", """
                {"science":"60","science_specialty":"化学"}
                """);
        long first = endedScene(db, channel);
        state(db, channel, first, player, character, """
                {"hp_current":"12","mp_current":"25","san_current":"92","san_session_start":"94",
                 "san_day_start":"92","san_day_loss":"16","credit_rating_current":"95"}
                """);
        long second = endedScene(db, channel);
        state(db, channel, second, player, character, """
                {"conditions":"  ","hp_current":"bad"}
                """);
        long third = endedScene(db, channel);
        state(db, channel, third, player, character, "{}");
        state(db, channel, third, player, alternate, """
                {"mp_current":"1"}
                """);
        state(db, neighboring, endedScene(db, neighboring), player, character, """
                {"mp_current":"2"}
                """);
        db.update("""
                INSERT INTO campaign_coc_skill_marks(channel_id,character_id,owner_id,skill_key,skill_label)
                VALUES (?,?,?,'science','科学（化学）')
                """, channel, character, player);
        oldMarkSource(db, channel, character, first, message(db, channel, player, "Detective · 科学（化学） · 技能 70 · 常规"));
        oldMarkSource(db, channel, character, second, message(db, channel, player, "Detective · 科学（物理学） · 技能 62 · 困难"));
        oldMarkSource(db, channel, character, third, null);
        return new Fixture(host, player, other, channel, neighboring, character, alternate, opponent, first, second, third);
    }

    private void verify(Database db, Fixture f) {
        var permissions = new Permissions(db);
        var campaigns = new Campaigns(db, permissions, event -> {}, null);
        var service = new CampaignPlaySessions(db, campaigns, json, event -> {});
        db.update("""
                UPDATE character_sheets SET revision=revision+1,
                    sheet_data=sheet_data || '{"con":"50","siz":"50","cthulhu_mythos":"20"}'::jsonb WHERE id=?
                """, f.character());
        long fourth = (long) service.start(f.channel(), f.host()).get("id");
        assertEquals(true, service.list(f.channel(), f.host()).stream().filter(scene -> scene.get("id").equals(f.first()))
                .findFirst().orElseThrow().get("hasCocCharacters"));
        assertEquals(false, service.list(f.channel(), f.other()).stream().filter(scene -> scene.get("id").equals(f.first()))
                .findFirst().orElseThrow().get("hasCocCharacters"));
        var prior = service.previousState(f.channel(), f.player(), fourth, f.character());
        var inherited = (JsonNode) prior.get("values");
        assertEquals(f.first(), prior.get("sessionId"));
        assertEquals("10", inherited.path("hp_current").asText());
        assertEquals("25", inherited.path("mp_current").asText());
        assertEquals("79", inherited.path("san_current").asText());
        assertEquals("92", inherited.path("san_day_start").asText());
        assertEquals("16", inherited.path("san_day_loss").asText());
        assertEquals("95", inherited.path("credit_rating_current").asText());
        assertEquals("92", ((JsonNode) service.characters(f.channel(), f.player(), f.first()).getFirst().get("values"))
                .path("san_current").asText());
        assertEquals(f.third(), service.previousState(f.channel(), f.player(), fourth, f.alternate()).get("sessionId"));
        assertEquals(404, assertThrows(ApiException.class, () -> service.previousState(f.channel(), f.other(), fourth, f.character())).status);
        assertEquals(404, assertThrows(ApiException.class, () -> service.previousState(f.neighboringChannel(), f.player(), fourth, f.character())).status);
        assertEquals(403, assertThrows(ApiException.class, () -> service.keeperMarks(f.channel(), f.player(), fourth)).status);

        service.save(f.channel(), f.player(), fourth, f.character(), json.createObjectNode().put("revision", 0).set("values", inherited));
        service.save(f.channel(), f.other(), fourth, f.opponent(),
                json.createObjectNode().put("revision", 0).set("values", json.createObjectNode()));
        // An old HTTP server writes the previously known fields only.
        db.update("""
                UPDATE campaign_play_characters SET state_values='{"hp_current":"9","san_current":"79","san_session_start":"79"}'
                WHERE session_id=? AND character_id=?
                """, fourth, f.character());
        var checks = service.checkPreview(f.channel(), f.player(), fourth, f.character()).checks();
        assertEquals(79, checks.stream().filter(check -> check.id().equals("san_current")).findFirst().orElseThrow().value());
        assertEquals(95, checks.stream().filter(check -> check.id().equals("credit_rating")).findFirst().orElseThrow().value());
        assertEquals("92", ((JsonNode) service.characters(f.channel(), f.player(), fourth).getFirst().get("values"))
                .path("san_day_start").asText());
        var clear = json.createObjectNode().put("revision", 1);
        clear.putObject("values").put("hp_current", "9").putNull("credit_rating_current").putNull("san_day_loss");
        var cleared = (JsonNode) service.save(f.channel(), f.player(), fourth, f.character(), clear).get("values");
        assertFalse(cleared.has("credit_rating_current"));
        assertFalse(cleared.has("san_day_loss"));
        assertEquals("92", cleared.path("san_day_start").asText());

        var firstMarks = service.skillMarks(f.channel(), f.player());
        assertEquals(3, firstMarks.size());
        assertTrue(firstMarks.stream().anyMatch(mark -> ((String) mark.get("skillKey")).startsWith("historical:")));
        var context = service.checkContext(f.channel(), f.player(), fourth, f.character());
        String chemistry = checkedKey(context, "science");
        String physics = checkedKey(context, "science_two");
        assertNotEquals(chemistry, physics);
        record(service, db, f.channel(), f.player(), fourth, f.character(), context, "science", true);
        var opponentContext = service.checkContext(f.channel(), f.other(), fourth, f.opponent());
        record(service, db, f.channel(), f.other(), fourth, f.opponent(), opponentContext, "science", true);
        assertTrue(service.skillMarks(f.channel(), f.other()).isEmpty());
        assertFalse(skill(service, f, fourth, f.character(), chemistry).marked());
        assertFalse(skill(service, f, fourth, f.opponent(), chemistry).marked());
        service.close(f.channel(), f.host(), fourth);
        service.correctMark(f.channel(), f.host(), fourth, f.character(), chemistry, true);
        assertTrue(skill(service, f, fourth, f.character(), chemistry).marked());
        assertFalse(skill(service, f, fourth, f.opponent(), chemistry).marked());
        service.correctMark(f.channel(), f.host(), f.second(), f.character(), physics, false);
        assertFalse(skill(service, f, f.second(), f.character(), physics).marked());

        var fourthCutoff = investigator(service, f, fourth, f.character()).settleThrough();
        assertNotNull(fourthCutoff);
        service.settleMarks(f.channel(), f.host(), fourth, f.character(), fourthCutoff);
        var settled = skill(service, f, fourth, f.character(), chemistry);
        assertTrue(settled.marked());
        assertFalse(settled.pending());
        assertEquals(3L, db.one("SELECT COUNT(*) AS count FROM campaign_coc_skill_mark_sources").get("count"));

        long fifth = (long) service.start(f.channel(), f.host()).get("id");
        db.update("""
                UPDATE character_sheets SET revision=revision+1,
                    sheet_data=sheet_data || '{"science_specialty":"天文学","science_two_specialty":"化学"}'::jsonb WHERE id=?
                """, f.character());
        service.save(f.channel(), f.player(), fifth, f.character(), json.createObjectNode().put("revision", 0).set("values", inherited));
        var moved = service.checkContext(f.channel(), f.player(), fifth, f.character());
        assertEquals(chemistry, checkedKey(moved, "science_two"));
        String astronomy = checkedKey(moved, "science");
        assertNotEquals(chemistry, astronomy);
        record(service, db, f.channel(), f.player(), fifth, f.character(), moved, "science_two", false);
        var fifthCutoff = investigator(service, f, fifth, f.character()).settleThrough();
        assertNotNull(fifthCutoff);
        // A successful check lands after the keeper reads the settlement confirmation.
        record(service, db, f.channel(), f.player(), fifth, f.character(), moved, "science", true);
        long automatic = record(service, db, f.channel(), f.player(), fifth, f.character(), moved, "science", false);
        var pending = service.skillMarks(f.channel(), f.player()).stream().filter(mark -> Boolean.TRUE.equals(mark.get("marked"))).toList();
        assertEquals(2, pending.size());
        assertEquals(3, ((List<?>) pending.stream().filter(mark -> chemistry.equals(mark.get("skillKey")))
                .findFirst().orElseThrow().get("sources")).size());
        assertEquals(automatic, ((Map<?,?>) ((List<?>) pending.stream().filter(mark -> astronomy.equals(mark.get("skillKey")))
                .findFirst().orElseThrow().get("sources")).getFirst()).get("messageId"));
        service.settleMarks(f.channel(), f.host(), fifth, f.character(), fifthCutoff);
        service.settleMarks(f.channel(), f.host(), fifth, f.character(), fifthCutoff);
        assertFalse(skill(service, f, fifth, f.character(), chemistry).pending());
        assertTrue(skill(service, f, fifth, f.character(), astronomy).pending());

        long oldMessage = message(db, f.channel(), f.player(), "Detective · 科学（Astronomy） · 技能 62 · 常规");
        db.update("""
                INSERT INTO campaign_coc_growth_rolls(channel_id,session_id,character_id,skill_key,skill_label,message_id,opposed)
                VALUES (?,?,?,'science:astronomy','科学（Astronomy）',?,false)
                """, f.channel(), fourth, f.character(), oldMessage);
        db.update("""
                INSERT INTO campaign_coc_growth_decisions(channel_id,session_id,character_id,skill_key,skill_label,marked)
                VALUES (?,?,?,'science:astronomy','科学（Astronomy）',false)
                """, f.channel(), fifth, f.character());
        assertFalse(skill(service, f, fifth, f.character(), astronomy).marked());
        service.correctMark(f.channel(), f.host(), fifth, f.character(), "science:astronomy", true);
        assertTrue(skill(service, f, fifth, f.character(), astronomy).marked());
        service.correctMark(f.channel(), f.host(), fifth, f.character(), astronomy, null);
        var automaticSkill = skill(service, f, fifth, f.character(), astronomy);
        assertTrue(automaticSkill.marked());
        assertFalse(automaticSkill.adjudicated());
        var legacyAndCurrent = service.skillMarks(f.channel(), f.player()).stream()
                .filter(mark -> astronomy.equals(mark.get("skillKey"))).findFirst().orElseThrow();
        var sources = ((List<?>) legacyAndCurrent.get("sources")).stream().map(row -> ((Map<?, ?>) row).get("messageId")).toList();
        assertEquals(2, sources.size());
        assertEquals(Set.of(oldMessage, automatic), Set.copyOf(sources));
    }

    private static String checkedKey(CharacterChecks.Context context, String id) {
        var check = CharacterChecks.preview(context).checks().stream().filter(item -> item.id().equals(id)).findFirst().orElseThrow();
        return CharacterChecks.growthIdentity(context, check);
    }

    private static CampaignCocGrowth.Skill skill(CampaignPlaySessions service, Fixture f, long session, long character, String key) {
        return investigator(service, f, session, character).skills().stream()
                .filter(item -> item.skillKey().equals(key)).findFirst().orElseThrow();
    }

    private static CampaignCocGrowth.Investigator investigator(CampaignPlaySessions service, Fixture f, long session, long character) {
        return service.keeperMarks(f.channel(), f.host(), session).stream().filter(item -> item.characterId() == character)
                .findFirst().orElseThrow();
    }

    private static long record(CampaignPlaySessions service, Database db, long channel, long player, long session, long character,
                               CharacterChecks.Context context, String id, boolean opposed) {
        var check = CharacterChecks.preview(context).checks().stream().filter(item -> item.id().equals(id)).findFirst().orElseThrow();
        var result = new CharacterChecks.Resolved(BuiltinRolls.parse("coc 60", sides -> 1), check, 0,
                CharacterChecks.growthIdentity(context, check), opposed, true);
        long message = message(db, channel, player, "Detective · " + check.label() + " · 普通");
        service.recordSuccess(channel, player, new CampaignPlaySessions.CheckRoll(session, character, result), message);
        return message;
    }

    private static long user(Database db, String name) {
        return id(db, "INSERT INTO users(email,password_hash,name) VALUES (?,'test',?) RETURNING id", name + "@example.invalid", name);
    }

    private static long room(Database db, long server, String name, long player, long other) {
        long channel = id(db, "INSERT INTO channels(server_id,name,kind,position) VALUES (?,?,'TABLETOP',0) RETURNING id", server, name);
        db.update("UPDATE campaign_sessions SET rule_system='COC7',started=true WHERE channel_id=?", channel);
        db.update("INSERT INTO campaign_participants(channel_id,server_id,user_id,status) VALUES (?,?,?,'PLAYER'),(?,?,?,'PLAYER')",
                channel, server, player, channel, server, other);
        return channel;
    }

    private static long card(Database db, long owner, String name, String values) {
        return id(db, """
                INSERT INTO character_sheets(owner_id,name,system_key,sheet_data,rule_name,fields,field_values)
                VALUES (?,?,'COC7',?::jsonb,'','[]'::jsonb,'[]'::jsonb) RETURNING id
                """, owner, name, values);
    }

    private static long endedScene(Database db, long channel) {
        return id(db, "INSERT INTO campaign_play_sessions(channel_id,ended_at) VALUES (?,now()+interval '1 minute') RETURNING id", channel);
    }

    private static void state(Database db, long channel, long session, long owner, long character, String values) {
        db.update("INSERT INTO campaign_play_characters(channel_id,session_id,character_id,owner_id,state_values) VALUES (?,?,?,?,?::jsonb)",
                channel, session, character, owner, values);
    }

    private static long message(Database db, long channel, long player, String check) {
        return id(db, """
                INSERT INTO messages(channel_id,author_id,body,dice_formula,dice_rolls,dice_total,dice_rule_name,dice_check_name,dice_outcome)
                VALUES (?,?,'Roll','coc 60',ARRAY[1],1,'CoC',?,'检定通过') RETURNING id
                """, channel, player, check);
    }

    private static void oldMarkSource(Database db, long channel, long character, long session, Long message) {
        db.update("""
                INSERT INTO campaign_coc_skill_mark_sources(channel_id,character_id,skill_key,session_id,message_id)
                VALUES (?,?,'science',?,?)
                """, channel, character, session, message);
    }

    private static long id(Database db, String sql, Object... values) { return (long) db.one(sql, values).get("id"); }
}
