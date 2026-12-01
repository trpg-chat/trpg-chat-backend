package chat.tabletop;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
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
            var spells = new CampaignCocSpells(db, campaigns, new CocLibrary(db, json));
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
