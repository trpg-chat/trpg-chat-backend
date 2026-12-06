package chat.tabletop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class CampaignCocSpellsTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "TRPG_TEST_POSTGRES_URL", matches = ".+")
    void broadcastAndPrivateSharesReachOnlyTheirIntendedPlayers() {
        var source = new PGSimpleDataSource();
        source.setURL(System.getenv("TRPG_TEST_POSTGRES_URL"));
        source.setPassword(System.getenv("TRPG_TEST_POSTGRES_PASSWORD"));
        String schema = "test_coc_spells_" + UUID.randomUUID().toString().replace("-", "");
        source.setCurrentSchema(schema);
        var jdbc = new JdbcTemplate(source);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        var db = new Database(jdbc);
        jdbc.execute("CREATE SCHEMA " + schema);
        try {
            Flyway.configure().dataSource(source).defaultSchema(schema)
                    .configuration(Map.of("flyway.postgresql.transactional.lock", "false")).load().migrate();
            var json = new ObjectMapper();
            var campaigns = new Campaigns(db, new Permissions(db), event -> {}, null);
            var library = new CocLibrary(db, json);
            var groups = new CocLibraryGroups(db);
            var transfer = new CocLibraryTransfer(db, library, groups, json);
            var spells = new CampaignCocSpells(db, campaigns, library, transfer, json);
            long host = user(db, "host"), first = user(db, "first"), second = user(db, "second"), viewer = user(db, "viewer");
            long server = id(db, "INSERT INTO servers(name,owner_id) VALUES ('Campaign',?) RETURNING id", host);
            for (long player : new long[]{first, second, viewer})
                db.update("INSERT INTO members(server_id,user_id,role) VALUES (?,?,'MEMBER')", server, player);
            db.update("INSERT INTO members(server_id,user_id,role) VALUES (?,?,'OWNER')", server, host);
            long room = id(db, "INSERT INTO channels(server_id,name,kind,position) VALUES (?,'Campaign','TABLETOP',0) RETURNING id", server);
            db.update("UPDATE campaign_sessions SET host_id=?,rule_system='COC7' WHERE channel_id=?", host, room);
            for (long player : new long[]{first, second})
                db.update("INSERT INTO campaign_participants(channel_id,server_id,user_id,status) VALUES (?,?,?,'PLAYER')", room, server, player);

            var common = new CampaignCocSpells.ShareInput(true, null, json.createObjectNode().put("name", "Common"));
            var secret = new CampaignCocSpells.ShareInput(false, first, json.createObjectNode().put("name", "Secret"));
            tx.executeWithoutResult(status -> spells.share(room, host, common));
            tx.executeWithoutResult(status -> spells.share(room, host, secret));
            assertEquals(2, spells.inbox(room, host).shares().size());
            assertEquals(2, spells.inbox(room, first).shares().size());
            assertEquals(1, spells.inbox(room, second).shares().size());
            assertFalse(spells.inbox(room, second).shares().getFirst().get("spell").toString().contains("Secret"));
            assertTrue(spells.inbox(room, viewer).shares().isEmpty());
            assertEquals(403, assertThrows(ApiException.class, () -> tx.executeWithoutResult(status ->
                    spells.share(room, viewer, common))).status);
            assertEquals(400, assertThrows(ApiException.class, () -> tx.executeWithoutResult(status ->
                    spells.share(room, first, new CampaignCocSpells.ShareInput(false, viewer, secret.spell())))).status);
            assertEquals(400, assertThrows(ApiException.class, () -> tx.executeWithoutResult(status ->
                    spells.share(room, host, new CampaignCocSpells.ShareInput(null, null, secret.spell())))).status);
            assertEquals(2, spells.inbox(room, first).shares().size());

            var weapon = json.createObjectNode().put("name", "Practice weapon").put("notes", "Sample");
            var bundle = new CampaignCocSpells.Bundle("Night expansion", "Test scenario", List.of(
                    new CampaignCocSpells.ShareEntry("SPELL", secret.spell()), new CampaignCocSpells.ShareEntry("WEAPON", weapon)));
            tx.executeWithoutResult(status -> spells.share(room, host, new CampaignCocSpells.ShareInput(false, first, null, bundle)));
            var privateGroup = spells.inbox(room, first).shares().getFirst();
            assertTrue(privateGroup.get("bundle").toString().contains("Practice weapon"));
            long groupShareId = (long) privateGroup.get("id");
            assertEquals(404, assertThrows(ApiException.class, () -> tx.executeWithoutResult(status -> spells.save(room, second, groupShareId))).status);
            tx.executeWithoutResult(status -> spells.save(room, first, groupShareId));
            tx.executeWithoutResult(status -> spells.save(room, first, groupShareId));
            assertEquals(List.of("SPELL", "WEAPON"), library.list(first).stream().map(CocLibrary.Entry::kind).toList());
            assertEquals("Night expansion", groups.list(first).getFirst().name());
            assertEquals(2, groups.list(first).getFirst().entryIds().size());
            assertEquals(true, spells.inbox(room, first).shares().getFirst().get("saved"));

            var single = new CampaignCocSpells.Bundle(null, null, List.of(new CampaignCocSpells.ShareEntry("WEAPON", weapon)));
            tx.executeWithoutResult(status -> spells.share(room, host, new CampaignCocSpells.ShareInput(true, null, null, single)));
            assertEquals(2, spells.inbox(room, second).shares().size());
            long singleId = (long) spells.inbox(room, first).shares().getFirst().get("id");
            tx.executeWithoutResult(status -> spells.save(room, first, singleId));
            assertEquals(2, library.list(first).size());

            var foreign = new CocLibraryGroups.GroupInput("Foreign", "", List.of(library.list(first).getFirst().id()), null);
            assertEquals(400, assertThrows(ApiException.class, () -> tx.executeWithoutResult(status -> groups.save(second, null, foreign))).status);
            assertTrue(groups.list(second).isEmpty());

            var expandedWeapon = weapon.deepCopy().put("notes", "Variant");
            var pack = new CocLibraryTransfer.Package("trpg-chat-coc-resources", 1,
                    List.of(new CocLibraryTransfer.PackEntry("existing", "SPELL", secret.spell()),
                            new CocLibraryTransfer.PackEntry("variant", "WEAPON", expandedWeapon)),
                    List.of(new CocLibraryTransfer.PackGroup("Night expansion", "Variant group", List.of("existing", "variant"))));
            var defaultImport = new CocLibraryTransfer.ImportInput(pack, false);
            assertEquals(List.of("REUSE", "CONFLICT_SKIPPED"), transfer.preview(first, defaultImport).entries().stream().map(CocLibraryTransfer.Decision::status).toList());
            assertEquals("INCOMPLETE_SKIPPED", transfer.preview(first, defaultImport).groups().getFirst().status());
            assertEquals(2, library.list(first).size());
            var retainConflicts = new CocLibraryTransfer.ImportInput(pack, true);
            var applied = tx.execute(status -> transfer.importPackage(first, retainConflicts));
            assertEquals("CONFLICT_COPIED", applied.groups().getFirst().status());
            assertEquals(3, library.list(first).size());
            assertEquals(2, groups.list(first).size());
            assertEquals("REUSE", transfer.preview(first, retainConflicts).groups().getFirst().status());
        } finally {
            jdbc.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private static long user(Database db, String name) {
        return id(db, "INSERT INTO users(email,password_hash,name) VALUES (?,'test',?) RETURNING id", name + "@example.invalid", name);
    }

    private static long id(Database db, String sql, Object... parameters) {
        return (long) db.one(sql, parameters).get("id");
    }
}
