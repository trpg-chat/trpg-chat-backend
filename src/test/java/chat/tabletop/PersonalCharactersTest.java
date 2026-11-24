package chat.tabletop;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PersonalCharactersTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void ownerReadsSeparateLegacyStateAndPreserveUnrelatedFields() {
        var db = new Database(null) {
            @Override List<Map<String, Object>> rows(String sql, Object... args) {
                assertTrue(sql.contains("WHERE owner_id=?"));
                assertArrayEquals(new Object[]{9L}, args);
                var row = new LinkedHashMap<String, Object>();
                row.put("system", "COC7");
                row.put("data", "{\"hp_current\":\"9\",\"hp_max\":\"12\",\"notes\":\"keep\"}");
                row.put("legacyPlayState", "{\"hp_current\":\"9\",\"conditions\":\"heterogeneous old note\"}");
                return List.of(row);
            }
        };
        var row = new PersonalCharacters(db, json, null).list(9).getFirst();
        var data = (com.fasterxml.jackson.databind.JsonNode)row.get("data");
        assertFalse(data.has("hp_current"));
        assertEquals("12", data.path("hp_max").textValue());
        assertEquals("keep", data.path("notes").textValue());
        var legacy = (com.fasterxml.jackson.databind.JsonNode)row.get("legacyPlayState");
        assertEquals("9", legacy.path("hp_current").textValue());
        assertEquals("heterogeneous old note", legacy.path("conditions").textValue());
    }

    @Test
    void acceptsFlatTextWithoutChangingNotesOrStableFieldKeys() throws Exception {
        var data = json.readTree("{\"ability.strength\":\"50\",\"currentHp\":\"12\",\"notes\":\"  line\\n  \"}");
        assertEquals(Map.of("ability.strength", "50", "currentHp", "12", "notes", "  line\n  "),
                PersonalCharacters.validateData(data));
    }

    @Test
    void rejectsTypedValuesAndUnsafeKeysRatherThanCoercingThem() throws Exception {
        for (String body : List.of("[]", "null", "{\"strength\":50}", "{\"strength\":true}",
                "{\"strength\":null}", "{\"strength\":{}}", "{\"strength\":[]}",
                "{\"bad key\":\"1\"}", "{\"1bad\":\"1\"}", "{\"属性\":\"1\"}")) {
            var data = json.readTree(body);
            assertInvalid(() -> PersonalCharacters.validateData(data));
        }
        assertInvalid(() -> PersonalCharacters.validateData(json.createObjectNode().put("a".repeat(65), "1")));
        assertInvalid(() -> PersonalCharacters.validateData(json.createObjectNode().put("notes", "\0")));
    }

    @Test
    void boundsFieldCountIndividualTextAndTotalText() {
        ObjectNode count = json.createObjectNode();
        for (int index = 0; index < 256; index++) count.put("f" + index, "");
        assertEquals(256, PersonalCharacters.validateData(count).size());
        count.put("extra", "");
        assertInvalid(() -> PersonalCharacters.validateData(count));
        assertDoesNotThrow(() -> PersonalCharacters.validateData(json.createObjectNode().put("notes", "n".repeat(4000))));
        assertInvalid(() -> PersonalCharacters.validateData(json.createObjectNode().put("notes", "n".repeat(4001))));
        ObjectNode total = json.createObjectNode();
        for (int index = 0; index < 8; index++) total.put("f" + index, "n".repeat(4000));
        assertDoesNotThrow(() -> PersonalCharacters.validateData(total));
        total.put("overflow", "n".repeat(1000));
        assertInvalid(() -> PersonalCharacters.validateData(total));
    }

    @Test
    void privateCardsAreQueriedThroughOwnerBeforeOtherValidation() {
        var db = new CardDatabase();
        var cards = new PersonalCharacters(db, json, null);
        db.visible = false;
        var error = assertThrows(ApiException.class, () -> cards.update(9, 42,
                new PersonalCharacters.SheetInput(null, null, null, null, null)));
        assertEquals(404, error.status);
        assertArrayEquals(new Object[] {9L, 42L}, db.lastReadArgs);
        assertEquals(0, db.updateCalls);
    }

    @Test
    void staleRevisionCannotOverwriteOrChangeCardSystem() {
        var db = new CardDatabase();
        var cards = new PersonalCharacters(db, json, null);
        var error = assertThrows(ApiException.class, () -> cards.update(9, 42,
                new PersonalCharacters.SheetInput("Updated", "COC7", 2, json.createObjectNode(), null)));
        assertEquals(409, error.status);
        assertArrayEquals(new Object[] {"Updated", "{}", 9L, 42L, 2}, db.lastUpdateArgs);
        assertInvalid(() -> cards.update(9, 42,
                new PersonalCharacters.SheetInput("Updated", "DND2024", 3, json.createObjectNode(), null)));
        assertEquals(1, db.updateCalls);
    }

    @Test
    void personalLegacyEditsRetainOriginalNumberValidation() {
        var db = new CardDatabase();
        db.system = "CUSTOM";
        var workshop = new CharacterWorkshop(db, null, json, null);
        var cards = new PersonalCharacters(db, json, workshop);
        assertInvalid(() -> cards.update(9, 42,
                new PersonalCharacters.SheetInput("Updated", "CUSTOM", 3, null, List.of("not a number"))));
        assertEquals(0, db.updateCalls);
    }

    private static void assertInvalid(org.junit.jupiter.api.function.Executable action) {
        assertEquals(400, assertThrows(ApiException.class, action).status);
    }

    private static class CardDatabase extends Database {
        boolean visible = true;
        String system = "COC7";
        Object[] lastReadArgs;
        Object[] lastUpdateArgs;
        int updateCalls;

        CardDatabase() { super(null); }

        @Override
        Map<String, Object> one(String sql, Object... args) {
            assertTrue(sql.contains("WHERE owner_id=? AND id=?"));
            lastReadArgs = args;
            if (!visible) throw ApiException.missing();
            var row = new LinkedHashMap<String, Object>();
            row.put("system", system);
            row.put("fields", "[{\"label\":\"STR\",\"type\":\"NUMBER\"}]");
            return row;
        }

        @Override
        int update(String sql, Object... args) {
            assertTrue(sql.contains("WHERE owner_id=? AND id=? AND revision=?"));
            updateCalls++;
            lastUpdateArgs = args;
            return 0;
        }
    }
}
