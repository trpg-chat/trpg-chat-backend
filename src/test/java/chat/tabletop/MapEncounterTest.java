package chat.tabletop;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;

class MapEncounterTest {
    @Test void roundsWrapOnlyAfterTheLastParticipant() {
        var order = List.of(11L, 8L, 14L);
        assertEquals(new MapEncounter.Turn(8, 2), MapEncounter.successor(order, new MapEncounter.Turn(11, 2)));
        assertEquals(new MapEncounter.Turn(11, 3), MapEncounter.successor(order, new MapEncounter.Turn(14, 2)));
        assertEquals(new MapEncounter.Turn(8, 3), MapEncounter.successor(List.of(8L), new MapEncounter.Turn(8, 2)));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "TRPG_TEST_POSTGRES_URL", matches = ".+")
    void migratesOldTokensAndEnforcesMovementGrantsAndTurnOrder() {
        String schema = "test_encounter_" + UUID.randomUUID().toString().replace("-", "");
        var source = new PGSimpleDataSource();
        source.setURL(System.getenv("TRPG_TEST_POSTGRES_URL"));
        source.setPassword(System.getenv("TRPG_TEST_POSTGRES_PASSWORD"));
        source.setCurrentSchema(schema);
        var jdbc = new JdbcTemplate(source);
        var db = new Database(jdbc);
        jdbc.execute("CREATE SCHEMA " + schema);
        try {
            var flyway = Flyway.configure().dataSource(source).defaultSchema(schema)
                    .configuration(Map.of("flyway.postgresql.transactional.lock", "false"));
            flyway.target("35").load().migrate();
            long gm = insert(db, "INSERT INTO users(email,password_hash,name) VALUES ('gm@example.test','test','GM') RETURNING id");
            long player = insert(db, "INSERT INTO users(email,password_hash,name) VALUES ('pc@example.test','test','PC') RETURNING id");
            long viewer = insert(db, "INSERT INTO users(email,password_hash,name) VALUES ('guest@example.test','test','Guest') RETURNING id");
            long outsider = insert(db, "INSERT INTO users(email,password_hash,name) VALUES ('other@example.test','test','Other') RETURNING id");
            long server = insert(db, "INSERT INTO servers(name,owner_id) VALUES ('Test server',?) RETURNING id", gm);
            db.update("INSERT INTO members(server_id,user_id,role) VALUES (?,?,'OWNER'),(?,?,'MEMBER'),(?,?,'MEMBER')",server,gm,server,player,server,viewer);
            long room = createRoom(db, server, "encounter", player, viewer);
            long otherRoom = createRoom(db, server, "second", player, viewer);
            long map = createScene(db, room, gm);
            long otherMap = createScene(db, otherRoom, gm);
            long first = createToken(db, room, map, "A");
            long second = createToken(db, room, map, "B");
            long foreign = createToken(db, otherRoom, otherMap, "C");
            flyway.target(MigrationVersion.LATEST).load().migrate();

            var tabletop = new Tabletop(db, new Permissions(db), null, event -> {});
            var json = new ObjectMapper();
            var profile = json.createObjectNode().put("profileVersion", 0).put("label","scout").put("color","red")
                    .put("sizeCells", 2).put("hp", 4).put("maxHp", 8).put("statusText","prone").put("initiative", 10);
            var destination = json.createObjectNode().put("x",0.6).put("y",0.3);
            assertThrows(ApiException.class, () -> tabletop.moveToken(room,player,map,first,destination));
            assertThrows(ApiException.class, () -> tabletop.updateTokenProfile(room,gm,map,first,profile.put("controllerId",outsider)));
            tabletop.updateTokenProfile(room,gm,map,first,profile.put("controllerId",player));
            assertEquals(409, assertThrows(ApiException.class, () -> tabletop.updateTokenProfile(room,gm,map,first,profile)).status);
            tabletop.moveToken(room,player,map,first,destination);
            db.update("UPDATE users SET banned=true WHERE id=?",player);
            assertEquals(404, assertThrows(ApiException.class, () -> tabletop.moveToken(room,player,map,first,destination)).status);
            db.update("UPDATE users SET banned=false WHERE id=?",player);
            tabletop.moveToken(room,gm,map,second,destination);
            assertEquals(403, assertThrows(ApiException.class, () -> tabletop.moveToken(room,viewer,map,first,destination)).status);
            assertEquals(403, assertThrows(ApiException.class, () -> tabletop.moveToken(room,player,map,second,destination)).status);
            assertEquals(404, assertThrows(ApiException.class, () -> tabletop.moveToken(room,player,map,foreign,destination)).status);
            assertEquals(409, assertThrows(ApiException.class, () -> tabletop.moveToken(room,player,otherMap,first,destination)).status);
            assertEquals(403, assertThrows(ApiException.class, () -> tabletop.updateTokenProfile(room,player,map,first,profile)).status);
            assertEquals(403, assertThrows(ApiException.class, () -> tabletop.removeToken(room,player,map,first)).status);
            tabletop.updateTokenProfile(room,gm,map,first,profile.putNull("controllerId").put("profileVersion",1));
            assertEquals(403, assertThrows(ApiException.class, () -> tabletop.moveToken(room,player,map,first,destination)).status);
            tabletop.updateTokenProfile(room,gm,map,second,profile.put("profileVersion",0).put("initiative", 14));
            var turn = json.createObjectNode().put("action","start").putNull("round").putNull("tokenId");
            assertEquals(403, assertThrows(ApiException.class, () -> tabletop.changeTurn(room,player,map,turn)).status);
            tabletop.changeTurn(room,gm,map,turn);
            assertEquals(second, jdbc.queryForObject("SELECT id FROM tabletop_map_tokens WHERE active_round=1", Long.class));
            turn.put("action","advance").put("tokenId",second).put("round",1);
            tabletop.changeTurn(room,gm,map,turn);
            assertEquals(409, assertThrows(ApiException.class, () -> tabletop.changeTurn(room,gm,map,turn)).status);
            tabletop.updateTokenProfile(room,gm,map,first,profile.put("profileVersion",2).putNull("initiative"));
            assertEquals(second, jdbc.queryForObject("SELECT id FROM tabletop_map_tokens WHERE active_round=2", Long.class));
            tabletop.removeToken(room,gm,map,second);
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM tabletop_map_tokens WHERE active_round IS NOT NULL", Integer.class));
        } finally {
            jdbc.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private long insert(Database db, String sql, Object... args) { return (long) db.one(sql,args).get("id"); }

    private long createRoom(Database db, long server, String name, long player, long viewer) {
        long id = insert(db, "INSERT INTO channels(server_id,name,kind,position) VALUES (?,?,'TABLETOP',0) RETURNING id",server,name);
        db.update("INSERT INTO campaign_participants(channel_id,server_id,user_id,status) VALUES (?,?,?,'PLAYER'),(?,?,?,'PLAYER')",
                id,server,player,id,server,viewer);
        return id;
    }

    private long createScene(Database db, long channel, long gm) {
        long id = insert(db, """
                INSERT INTO tabletop_files(channel_id,uploader_id,name,content_type,size,contents)
                VALUES (?,?,'map','image/png',1,decode('00','hex')) RETURNING id
                """,channel,gm);
        db.update("INSERT INTO tabletop_settings(channel_id,map_file_id) VALUES (?,?)",channel,id);
        return id;
    }

    private long createToken(Database db, long room, long file, String name) {
        return insert(db,"INSERT INTO tabletop_map_tokens(channel_id,file_id,label,color,x,y) VALUES (?,?,?,'blue',0,0) RETURNING id",room,file,name);
    }
}
