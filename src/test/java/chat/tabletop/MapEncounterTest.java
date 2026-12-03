package chat.tabletop;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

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
            flyway.target("38").load().migrate();
            db.update("UPDATE tabletop_map_tokens SET initiative=12,active_round=3 WHERE id=?", foreign);
            db.update("INSERT INTO tabletop_map_grids(channel_id,file_id,cell_size,offset_x,offset_y,visible) VALUES (?,?,80,12,5,false)",
                    otherRoom, otherMap);
            flyway.target(MigrationVersion.LATEST).load().migrate();

            var tabletop = new Tabletop(db, new Permissions(db), null, event -> {});
            var json = new ObjectMapper();
            var older = tabletop.state(otherRoom, gm).mapScene();
            assertTrue(older.encounterEnabled());
            assertEquals(3, older.tokens().getFirst().get("activeRound"));
            assertEquals(new Tabletop.Grid(80, 12, 5, false, true), older.grid());
            db.update("UPDATE tabletop_map_tokens SET active_round=NULL WHERE id=?", foreign);
            assertFalse(tabletop.state(room, gm).mapScene().encounterEnabled());
            assertFalse(tabletop.state(room, gm).mapScene().grid().enabled());
            var oldGrid = json.createObjectNode().put("cellSize", 32).put("offsetX", 1).put("offsetY", 2).put("visible", false);
            var strictGrid = oldGrid.deepCopy().put("enabled", true);
            assertEquals(403, assertThrows(ApiException.class, () -> tabletop.updateGrid(room, viewer, map, strictGrid)).status);
            tabletop.updateGrid(room, gm, map, strictGrid);
            assertEquals(new Tabletop.Grid(32, 1, 2, false, true), tabletop.state(room, player).mapScene().grid());
            tabletop.updateGrid(room, gm, map, strictGrid.put("enabled", false));
            tabletop.updateGrid(room, gm, map, oldGrid.put("cellSize", 40));
            assertFalse(tabletop.state(room, gm).mapScene().grid().enabled());
            tabletop.updateGrid(room, gm, map, oldGrid.put("visible", true));
            assertTrue(tabletop.state(room, gm).mapScene().grid().enabled());
            assertEquals(400, assertThrows(ApiException.class, () -> tabletop.updateEncounter(room, gm, map, json.createObjectNode())).status);
            var mode = json.createObjectNode().put("enabled", true);
            assertEquals(403, assertThrows(ApiException.class, () -> tabletop.updateEncounter(room, viewer, map, mode)).status);
            assertEquals(409, assertThrows(ApiException.class, () -> tabletop.updateEncounter(room, gm, otherMap, mode)).status);
            db.update("UPDATE tabletop_map_tokens SET hp=4,max_hp=8 WHERE id=?",first);
            var profile = json.createObjectNode().put("profileVersion", 0).put("label","scout").put("color","red")
                    .put("sizeCells", 2).put("statusText","prone").put("initiative", 10);
            var destination = json.createObjectNode().put("x",0.6).put("y",0.3);
            assertThrows(ApiException.class, () -> tabletop.moveToken(room,player,map,first,destination));
            assertThrows(ApiException.class, () -> tabletop.updateTokenProfile(room,gm,map,first,profile.put("controllerId",outsider)));
            var legacyProfile = profile.deepCopy().put("controllerId",player).putNull("hp").putNull("maxHp");
            tabletop.updateTokenProfile(room,gm,map,first,legacyProfile);
            var visibleToken = tabletop.state(room,viewer).mapScene().tokens().stream()
                    .filter(token -> Long.valueOf(first).equals(token.get("id"))).findFirst().orElseThrow();
            assertEquals("scout", visibleToken.get("label"));
            assertFalse(visibleToken.containsKey("hp"));
            assertFalse(visibleToken.containsKey("maxHp"));
            assertEquals(Map.of("hp",4,"maxHp",8), db.one("SELECT hp,max_hp FROM tabletop_map_tokens WHERE id=?",first));
            profile.put("controllerId",player);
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
            assertEquals(409, assertThrows(ApiException.class, () -> tabletop.changeTurn(room,gm,map,turn)).status);
            tabletop.updateEncounter(room,gm,map,mode);
            tabletop.changeTurn(room,gm,map,turn);
            assertEquals(second, jdbc.queryForObject("SELECT id FROM tabletop_map_tokens WHERE active_round=1", Long.class));
            turn.put("action","advance").put("tokenId",second).put("round",1);
            tabletop.updateEncounter(room,gm,map,mode.put("enabled",false));
            assertEquals(409, assertThrows(ApiException.class, () -> tabletop.changeTurn(room,gm,map,turn)).status);
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
                    () -> db.update("UPDATE tabletop_map_tokens SET active_round=2 WHERE id=?", second));
            assertEquals(second, jdbc.queryForObject("SELECT id FROM tabletop_map_tokens WHERE active_round=1", Long.class));
            tabletop.updateEncounter(room,gm,map,mode.put("enabled",true));
            tabletop.changeTurn(room,gm,map,turn);
            assertEquals(409, assertThrows(ApiException.class, () -> tabletop.changeTurn(room,gm,map,turn)).status);
            tabletop.updateTokenProfile(room,gm,map,first,profile.put("profileVersion",2).putNull("initiative"));
            assertEquals(second, jdbc.queryForObject("SELECT id FROM tabletop_map_tokens WHERE active_round=2", Long.class));
            tabletop.removeToken(room,gm,map,second);
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM tabletop_map_tokens WHERE active_round IS NOT NULL", Integer.class));
            checkTokenImages(db, new TransactionTemplate(new DataSourceTransactionManager(source)), gm, viewer, room, map, otherRoom, otherMap);
            verifyGridUploadModes(db, room, gm);
        } finally {
            jdbc.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private void verifyGridUploadModes(Database db, long room, long gm) {
        var json = new ObjectMapper();
        var service = new Tabletop(db, new Permissions(db), new RedisState(null) {
            @Override void limit(String bucket, String key, int maximum, int seconds) {}
        }, event -> {});
        var controller = new TabletopController(service);
        var actor = new Accounts.Identity(gm, false, "test");
        var image = TestMapImage.png(17, 13);
        var empty = service.updateSettings(room, gm, json.createObjectNode().putNull("mapFileId"));
        assertTrue(empty.supportsGridUploadModes());
        assertNull(empty.mapScene());
        assertEquals(400, assertThrows(ApiException.class, () -> controller.uploadMap(actor, room, image, "unknown")).status);
        assertNull(service.state(room, gm).mapScene());
        for (String mode : List.of("off", "embedded", "overlay")) {
            var result = controller.uploadMap(actor, room, image, mode);
            assertEquals(mode, result.get("gridMode"));
            var scene = service.state(room, gm).mapScene();
            assertEquals(result.get("id"), scene.fileId());
            assertEquals(!"off".equals(mode), scene.grid().enabled());
            assertEquals("overlay".equals(mode), scene.grid().visible());
            assertEquals(64, scene.grid().cellSize());
        }
        long active = service.state(room, gm).mapScene().fileId();
        controller.upload(actor, room, image);
        assertEquals(active, service.state(room, gm).mapScene().fileId());
        assertEquals(400, assertThrows(ApiException.class, () -> controller.newGridMap(actor, room, image)).status);
        controller.newGridMap(actor, room, TestMapImage.png(64,128));
        assertEquals(new Tabletop.Grid(64,0,0,true,true), service.state(room, gm).mapScene().grid());
    }

    private void checkTokenImages(Database db, TransactionTemplate tx, long gm, long viewer, long room, long map, long otherRoom, long otherMap) {
        var service = new Tabletop(db,new Permissions(db),new RedisState(null) {
            @Override void limit(String group, String key, int maximum, int seconds) {}
        }, event -> {});
        var token = new ObjectMapper().createObjectNode().put("label","Rook").put("color","green").put("x",0.3).put("y",0.4);
        var art = TestMapImage.png(17,13);
        var invalid = new TestMapImage("wrong.png","image/png","invalid".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        int before = service.state(room,viewer).mapScene().tokens().size();
        assertThrows(ApiException.class,() -> tx.executeWithoutResult(s -> service.addImageToken(room,gm,map,token,invalid)));
        assertEquals(before,service.state(room,viewer).mapScene().tokens().size());
        assertThrows(ApiException.class,() -> service.addImageToken(room,viewer,map,token,art));
        tx.executeWithoutResult(s -> service.addImageToken(room,gm,map,token,art));
        var state = service.state(room,viewer);
        var rook = state.mapScene().tokens().stream().filter(t -> "Rook".equals(t.get("label"))).findFirst().orElseThrow();
        long id = (long) rook.get("id");
        long image = (long) rook.get("imageFileId");
        assertFalse(state.files().stream().anyMatch(f -> f.get("id").equals(image)));
        assertArrayEquals(art.getBytes(),service.file(room,viewer,image,false).getBody());
        assertThrows(ApiException.class,() -> service.file(otherRoom,gm,image,false));
        assertThrows(ApiException.class,() -> service.changeTokenImage(otherRoom,gm,otherMap,id,image,art));
        assertThrows(ApiException.class,() -> service.changeTokenImage(room,viewer,map,id,image,null));
        assertThrows(ApiException.class,() -> tx.executeWithoutResult(s -> service.changeTokenImage(room,gm,map,id,image,invalid)));
        assertArrayEquals(art.getBytes(),service.file(room,viewer,image,false).getBody());
        tx.executeWithoutResult(s -> service.changeTokenImage(room,gm,map,id,image,art));
        long replacement = (long) db.one("SELECT id FROM tabletop_files WHERE token_id=?",id).get("id");
        assertNotEquals(image,replacement);
        assertEquals(409,assertThrows(ApiException.class,() -> service.changeTokenImage(room,gm,map,id,image,null)).status);
        tx.executeWithoutResult(s -> service.changeTokenImage(room,gm,map,id,replacement,null));
        assertTrue(db.find("SELECT id FROM tabletop_files WHERE token_id=?",id).isEmpty());
        assertTrue(service.state(room,viewer).mapScene().tokens().stream().anyMatch(t -> t.get("id").equals(id)));
        tx.executeWithoutResult(s -> service.changeTokenImage(room,gm,map,id,0,art));
        tx.executeWithoutResult(s -> service.removeToken(room,gm,map,id));
        assertTrue(db.find("SELECT id FROM tabletop_files WHERE token_id=?",id).isEmpty());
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
