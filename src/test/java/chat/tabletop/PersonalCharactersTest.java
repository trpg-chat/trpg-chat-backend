package chat.tabletop;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
        var row = new PersonalCharacters(db, json).list(9).getFirst();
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
    void boundsCocPortraitSeparatelyAndRejectsOtherDataUrls() {
        byte[] jpeg = new byte[5000];
        jpeg[0] = jpeg[4998] = (byte) 0xff;
        jpeg[1] = (byte) 0xd8;
        jpeg[4999] = (byte) 0xd9;
        String portrait = "data:image/jpeg;base64," + java.util.Base64.getEncoder().encodeToString(jpeg);
        var data = json.createObjectNode().put("portrait", portrait);
        assertEquals(portrait, PersonalCharacters.validateData(data, true).get("portrait"));
        assertInvalid(() -> PersonalCharacters.validateData(data));
        data.put("portrait", portrait.replace("image/jpeg", "image/svg+xml"));
        assertInvalid(() -> PersonalCharacters.validateData(data, true));
        data.put("portrait", "data:image/jpeg;base64,AAAA");
        assertInvalid(() -> PersonalCharacters.validateData(data, true));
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
        var cards = new PersonalCharacters(db, json);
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
        var cards = new PersonalCharacters(db, json);
        var error = assertThrows(ApiException.class, () -> cards.update(9, 42,
                new PersonalCharacters.SheetInput("Updated", "COC7", 2, json.createObjectNode(), null)));
        assertEquals(409, error.status);
        assertArrayEquals(new Object[] {"Updated", "{}", 9L, 42L, 2}, db.lastUpdateArgs);
        assertInvalid(() -> cards.update(9, 42,
                new PersonalCharacters.SheetInput("Updated", "DND2024", 3, json.createObjectNode(), null)));
        assertEquals(1, db.updateCalls);
    }

    @Test
    void personalLegacyCardsAreReadOnly() {
        var db = new CardDatabase();
        db.system = "CUSTOM";
        var cards = new PersonalCharacters(db, json);
        assertInvalid(() -> cards.update(9, 42,
                new PersonalCharacters.SheetInput("Updated", "CUSTOM", 3, null, List.of("42"))));
        assertEquals(0, db.updateCalls);
    }

    @Test
    void standardCreationDistinguishesANewCardFromAnExistingBlankSheet() {
        var db = new CardDatabase() {
            private String data = "{}";

            @Override Map<String, Object> one(String sql, Object... args) {
                var row = super.one(sql, args);
                row.put("data", data);
                return row;
            }

            @Override int update(String sql, Object... args) {
                super.update(sql, args);
                data = (String) args[1];
                return 1;
            }
        };
        var cards = new PersonalCharacters(db, json);
        var data = json.createObjectNode().put("cthulhu_mythos", "8").put("coc_skill_parts", "{\"cthulhu_mythos\":[0,8]}");
        var input = new PersonalCharacters.SheetInput("Investigator", "COC7", 3, data, null, true);
        assertInvalid(() -> cards.create(9, input));
        var updated = (com.fasterxml.jackson.databind.JsonNode) cards.update(9, 42, input).get("data");
        assertEquals("8", updated.path("cthulhu_mythos").asText());
    }

    @Test
    void validatesCustomSkillTotalsAndReservesInterestSpentByPreset() {
        String custom = """
                [{"id":"a1","name":"古籍修复","base":5,"occupation":50,"interest":10,"career":true}]
                """;
        CocCustomSkills.validate(Map.of("int", "75", CocCustomSkills.PRESET_INTEREST, "140", CocCustomSkills.FIELD, custom));
        assertInvalid(() -> CocCustomSkills.validate(Map.of("int", "75", CocCustomSkills.PRESET_INTEREST, "141", CocCustomSkills.FIELD, custom)));
        assertInvalid(() -> CocCustomSkills.validate(Map.of(CocCustomSkills.FIELD, custom)));
        assertInvalid(() -> CocCustomSkills.read(custom.replace("true", "false")));
        assertEquals(65, CocCustomSkills.read(custom).getFirst().total());
    }

    @Test
    void validatesConfiguredInterestBudgetAndBuiltInAllocations() {
        var data = new java.util.HashMap<>(Map.of(
                "int", "5", "spot_hidden", "45", "library_use", "23",
                CocCustomSkills.INTEREST_BUDGET, "25", CocCustomSkills.PRESET_INTEREST, "2",
                CocCustomSkills.INTEREST_ALLOCATIONS, "{\"spot_hidden\":20,\"library_use\":3}"));
        CocCustomSkills.validate(data);
        data.put(CocCustomSkills.INTEREST_BUDGET, "24");
        assertInvalid(() -> CocCustomSkills.validate(data));
        data.remove(CocCustomSkills.INTEREST_BUDGET);
        assertInvalid(() -> CocCustomSkills.validate(data));
        data.put("int", "20");
        CocCustomSkills.validate(data);
        data.put("spot_hidden", "19");
        assertInvalid(() -> CocCustomSkills.validate(data));
        data.put("cthulhu_mythos", "1");
        data.put(CocCustomSkills.INTEREST_ALLOCATIONS, "{\"cthulhu_mythos\":1}");
        assertInvalid(() -> CocCustomSkills.validate(data));
    }

    @Test
    void creditRatingInterestCountsAgainstItsBudgetAndCannotExceedTheSkillTotal() {
        var data = new java.util.HashMap<>(Map.of("credit_rating", "30", "int", "15",
                CocCustomSkills.INTEREST_ALLOCATIONS, "{\"credit_rating\":30}"));
        CocCustomSkills.validate(data);
        data.put("int", "14");
        assertInvalid(() -> CocCustomSkills.validate(data));
        data.put("int", "15");
        data.put("credit_rating", "29");
        assertInvalid(() -> CocCustomSkills.validate(data));
    }

    @Test
    void structuredAndLegacyCocSkillsBothRemainAvailableForChecks() {
        var data = json.createObjectNode()
                .put("additional_skills", "纸张鉴定30%")
                .put(CocCustomSkills.FIELD, """
                        [{"id":"a1","name":"古籍修复","base":5,"occupation":50,"interest":10,"career":true}]
                        """);
        var checks = CharacterChecks.preview(new CharacterChecks.Context("沈知秋", "COC7", 1, 1,
                data, json.createObjectNode())).checks();
        assertTrue(checks.stream().anyMatch(check -> check.id().equals("customa1") && check.value() == 65));
        assertTrue(checks.stream().anyMatch(check -> check.label().equals("纸张鉴定") && check.value() == 30));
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
