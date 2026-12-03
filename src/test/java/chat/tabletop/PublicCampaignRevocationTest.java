package chat.tabletop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class PublicCampaignRevocationTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "TRPG_TEST_POSTGRES_URL", matches = ".+")
    void removingAnApprovedPlayerRevokesOnlyTheirRoomAcrossApiVersions() {
        var source = new PGSimpleDataSource();
        source.setURL(System.getenv("TRPG_TEST_POSTGRES_URL"));
        if (System.getenv("TRPG_TEST_POSTGRES_PASSWORD") != null) {
            source.setPassword(System.getenv("TRPG_TEST_POSTGRES_PASSWORD"));
        }
        String schema = "test_revoke_" + UUID.randomUUID().toString().replace("-", "");
        source.setCurrentSchema(schema);
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE SCHEMA " + schema);
        try {
            Flyway.configure().dataSource(source).defaultSchema(schema)
                    .configuration(Map.of("flyway.postgresql.transactional.lock", "false")).load().migrate();
            new TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(tx -> {
                var events = new ArrayList<Object>();
                var db = new Database(jdbc);
                var rooms = new Rooms(db, events::add, new Permissions(db));
                var json = new ObjectMapper();
                var campaigns = new PublicCampaigns(db, rooms, json, events::add);
                long host = user(db, "host"), player = user(db, "player"), other = user(db, "other");
                long regular = (long) rooms.create(player, "Original server", null, null).get("id");
                var room = campaigns.create(host, json.createObjectNode()
                        .put("title", "Recruitment").put("description", "Test").put("schedule", "Today")
                        .put("format", "ONE_SHOT").put("visibility", "PUBLIC").put("audienceAllowed", true));
                long id = (long) room.get("id"), server = (long) room.get("serverId"), channel = (long) room.get("channelId");
                campaigns.apply(id, player, new PublicCampaigns.ApplicationInput("Ready", null));
                assertEquals(false, campaigns.detail(id, player).get("canEnter"));
                campaigns.review(id, host, player, new PublicCampaigns.Review("APPROVE", "", 1));
                assertEquals(true, campaigns.detail(id, player).get("canEnter"));
                db.update("INSERT INTO messages(channel_id,author_id,body) VALUES (?,?,?)", channel, player, "History");

                assertEquals(403, assertThrows(ApiException.class, () -> campaigns.removePlayer(id, other, player)).status);
                events.clear();
                assertEquals(0, campaigns.removePlayer(id, host, player).get("playerCount"));
                assertTrue(events.contains(new Rooms.AccessChanged(server, player)));
                assertTrue(events.contains(new Tabletop.Changed(channel, true)));
                var removed = campaigns.detail(id, player);
                assertEquals("REVOKED", removed.get("applicationStatus"));
                assertEquals(false, removed.get("canEnter"));
                assertFalse(removed.containsKey("channelId"));
                assertEquals(403, assertThrows(ApiException.class, () -> campaigns.observe(id, player)).status);
                assertEquals(409, assertThrows(ApiException.class, () ->
                        campaigns.apply(id, player, new PublicCampaigns.ApplicationInput("", null))).status);

                // The previous API version admits a spectator by inserting a membership.
                assertEquals(0, db.update("INSERT INTO members(server_id,user_id,role) VALUES (?,?,'MEMBER')", server, player));
                assertEquals(true, campaigns.observe(id, other).get("canEnter"));
                assertEquals("OWNER", rooms.membership(regular, player).get("role"));
                assertEquals("History", db.one("SELECT body FROM messages WHERE channel_id=?", channel).get("body"));
                events.clear();
                campaigns.removePlayer(id, host, player);
                assertTrue(events.isEmpty());
            });
        } finally {
            jdbc.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private static long user(Database db, String name) {
        return (long) db.one("INSERT INTO users(email,password_hash,name) VALUES (?,'test',?) RETURNING id",
                name + "@example.invalid", name).get("id");
    }
}
