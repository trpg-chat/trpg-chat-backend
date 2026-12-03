package chat.tabletop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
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

class MapAnnotationsTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void geometryChecksEveryPointAndDropsUnrecognizedFields() throws Exception {
        var points = JSON.readTree("[{\"x\":1,\"y\":0,\"extra\":\"ignored\"},{\"x\":0,\"y\":1}]");
        assertFalse(Tabletop.annotationPoints("fog", points).get(0).has("extra"));
        var stored = new Tabletop.Annotation(1, "fog", "庭院", points.toString());
        assertEquals(points, JSON.readTree(JSON.writeValueAsBytes(stored)).path("points"));
        assertThrows(ApiException.class, () -> Tabletop.annotationPoints("pin", points));
        assertThrows(ApiException.class, () -> Tabletop.annotationPoints("unknown", points));
        for (String bad : List.of("[]", "[{}]", "[{\"x\":0,\"y\":0},{\"x\":0,\"y\":0}]",
                "[{\"x\":0,\"y\":0},{\"x\":1.1,\"y\":1}]", "[{\"x\":\"0\",\"y\":0},{\"x\":1,\"y\":1}]")) {
            assertThrows(ApiException.class, () -> Tabletop.annotationPoints("route", JSON.readTree(bad)));
        }
        assertThrows(ApiException.class, () -> Tabletop.annotationPoints("fog", JSON.readTree("[{\"x\":0,\"y\":0},{\"x\":0,\"y\":1}]")));
        var many = JSON.createArrayNode();
        for (int i = 0; i < 64; i++) many.addObject().put("x", i % 2).put("y", 0);
        assertEquals(64, Tabletop.annotationPoints("route", many).size());
        many.addObject().put("x", 0).put("y", 0);
        assertThrows(ApiException.class, () -> Tabletop.annotationPoints("route", many));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "TRPG_TEST_POSTGRES_URL", matches = ".+")
    void sceneScopesAnnotationsToTheActiveFileAndManagerWhileBroadcastingToViewers() {
        var source = new PGSimpleDataSource();
        source.setURL(System.getenv("TRPG_TEST_POSTGRES_URL"));
        source.setPassword(System.getenv("TRPG_TEST_POSTGRES_PASSWORD"));
        String schema = "test_map_annotations_" + UUID.randomUUID().toString().replace("-", "");
        source.setCurrentSchema(schema);
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE SCHEMA " + schema);
        try {
            Flyway.configure().dataSource(source).defaultSchema(schema)
                    .configuration(Map.of("flyway.postgresql.transactional.lock", "false")).load().migrate();
            new TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(status -> {
                var db = new Database(jdbc);
                var events = new ArrayList<Object>();
                var service = new Tabletop(db, new Permissions(db), null, events::add);
                long host = user(db, "host"), viewer = user(db, "viewer");
                long server = (long) db.one("INSERT INTO servers(name,owner_id) VALUES ('Game',?) RETURNING id", host).get("id");
                db.update("INSERT INTO members(server_id,user_id,role) VALUES (?,?,'OWNER'),(?,?,'MEMBER')", server, host, server, viewer);
                long room = (long) db.one("INSERT INTO channels(server_id,name,position,kind) VALUES (?,'Map',0,'TABLETOP') RETURNING id", server).get("id");
                long file = file(db, room, host), other = file(db, room, host);
                service.updateSettings(room, host, JSON.createObjectNode().put("mapFileId", file));
                var fog = JSON.createObjectNode().put("kind", "fog").put("label", "庭院");
                var points = fog.putArray("points");
                points.addObject().put("x", 1).put("y", 1);
                points.addObject().put("x", 0).put("y", 0);
                events.clear();
                assertEquals(403, assertThrows(ApiException.class, () -> service.addAnnotation(room, viewer, file, fog)).status);
                service.addAnnotation(room, host, file, fog);
                var saved = service.state(room, viewer).mapScene().annotations().getFirst();
                assertEquals("庭院", saved.label());
                assertEquals(List.of(new Tabletop.Changed(room)), events);
                assertEquals(403, assertThrows(ApiException.class, () -> service.removeAnnotation(room, viewer, file, saved.id())).status);
                service.updateSettings(room, host, JSON.createObjectNode().put("mapFileId", other));
                assertTrue(service.state(room, viewer).mapScene().annotations().isEmpty());
                assertEquals(409, assertThrows(ApiException.class, () -> service.removeAnnotation(room, host, file, saved.id())).status);
                assertEquals(404, assertThrows(ApiException.class, () -> service.removeAnnotation(room, host, other, saved.id())).status);
                service.updateSettings(room, host, JSON.createObjectNode().put("mapFileId", file));
                service.removeAnnotation(room, host, file, saved.id());
                assertTrue(service.state(room, viewer).mapScene().annotations().isEmpty());
                verifyPlayerPing(db, room, viewer, file, other);
            });
        } finally {
            jdbc.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private static void verifyPlayerPing(Database db, long room, long viewer, long file, long otherFile) {
        var events = new ArrayList<Object>();
        var limiter = new RedisState(null) {
            @Override void limit(String bucket, String key, int max, int seconds) {
                assertEquals("map-ping", bucket);
                assertEquals(Long.toString(viewer), key);
                assertEquals(4, max);
                assertEquals(10, seconds);
            }
        };
        var service = new Tabletop(db, new Permissions(db), limiter, events::add);
        var body = JSON.createObjectNode().put("x", 0.25).put("y", 1);
        assertEquals(403, assertThrows(ApiException.class, () -> service.ping(room, viewer, file, body)).status);
        db.update("INSERT INTO tabletop_map_tokens(channel_id,file_id,label,color,x,y,controller_id) VALUES (?,?,'Knight','blue',0.5,0.5,?)",
                room, file, viewer);
        long start = System.currentTimeMillis();
        var ping = service.ping(room, viewer, file, body);
        assertEquals("viewer", ping.authorName());
        assertEquals(0.25, ping.x());
        assertTrue(ping.expiresAt() >= start + 6000 && ping.expiresAt() <= System.currentTimeMillis() + 6000);
        assertEquals(List.of(new Tabletop.MapPingSent(room, ping)), events);
        assertEquals(409, assertThrows(ApiException.class, () -> service.ping(room, viewer, otherFile, body)).status);
        db.update("UPDATE tabletop_map_tokens SET controller_id=NULL WHERE channel_id=? AND file_id=?", room, file);
        assertEquals(403, assertThrows(ApiException.class, () -> service.ping(room, viewer, file, body)).status);
        assertEquals(1, events.size());
    }

    private static long user(Database db, String name) {
        return (long) db.one("INSERT INTO users(email,password_hash,name) VALUES (?,'test',?) RETURNING id",
                name + "@example.invalid", name).get("id");
    }

    private static long file(Database db, long room, long actor) {
        return (long) db.one("INSERT INTO tabletop_files(channel_id,uploader_id,name,content_type,size,contents) VALUES (?,?,'map','image/png',1,?) RETURNING id",
                room, actor, new byte[] { 0 }).get("id");
    }
}
