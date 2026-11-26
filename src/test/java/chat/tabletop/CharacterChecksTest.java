package chat.tabletop;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class CharacterChecksTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void cocUsesCurrentResourcesAndCardSkillBases() throws Exception {
        var context = context("COC7", """
                {"pow":"70","luck_initial":"60","dex":"55","edu":"80","dodge":"",
                 "spot_hidden":"66","additional_skills":"操作重型机械42%\\n科学（物理学）45%\\n成长记录"}
                """, """
                {"san_current":"0","luck_current":"33"}
                """);
        assertEquals(0, check(context, "san_current").value());
        assertEquals(33, check(context, "luck_current").value());
        assertEquals(27, check(context, "dodge").value());
        assertEquals(80, check(context, "language_own").value());
        assertEquals(66, check(context, "spot_hidden").value());
        assertEquals(45, check(context, "extra1").value());
        var result = CharacterChecks.roll(context,
                new CharacterChecks.Request(2, 3, "san_current", null, null, null, null, null));
        assertEquals("失败 · 目标 0", result.outcome());
        assertEquals("测试角色 · 理智检定", result.checkName());
    }

    @Test void dndCombinesCardTrainingAndSessionExhaustion() throws Exception {
        var context = context("DND2024", """
                {"level":"5","dexterity":"9","wisdom":"16","perceptionTraining":"expertise","perceptionBonus":"1",
                 "wisdomSaveTraining":"proficient","wisdomSaveBonus":"2","initiativeBonus":"2",
                 "spellcastingAbility":"wisdom","spellAttackBonus":"1"}
                """, """
                {"exhaustion":"2","hitPoints":"0","deathSaveSuccesses":"2"}
                """);
        assertEquals(-5, check(context, "dexterity").value());
        assertEquals(6, check(context, "perception").value());
        assertEquals(4, check(context, "wisdomSave").value());
        assertEquals(-3, check(context, "initiative").value());
        assertEquals(3, check(context, "spellAttack").value());
        assertEquals(-4, check(context, "death").value());
        var result = CharacterChecks.roll(context,
                new CharacterChecks.Request(2, 3, "perception", 30, null, null, "adv", 1));
        assertEquals("dnd check 30 +7 adv", result.formula());
        assertEquals(2, result.rolls().split(",").length);
        assertTrue(result.checkName().contains("察觉"));
        assertTrue(result.outcome().startsWith("失败"));
    }

    @Test void stalePreviewAndUnavailableChecksCannotBeRolled() throws Exception {
        var context = context("DND2024", "{}", """
                {"hitPoints":"0","deathSaveSuccesses":"3"}
                """);
        assertEquals(409, assertThrows(ApiException.class, () -> CharacterChecks.roll(context,
                new CharacterChecks.Request(2, 2, "initiative", null, null, null, null, null))).status);
        assertEquals(400, assertThrows(ApiException.class, () -> CharacterChecks.roll(context,
                new CharacterChecks.Request(2, 3, "death", null, null, null, null, null))).status);
        assertEquals(400, assertThrows(ApiException.class, () -> CharacterChecks.roll(context,
                new CharacterChecks.Request(2, 3, "spellAttack", null, null, null, null, null))).status);
    }

    @Test void namedCocCommandsUseCurrentLuckAndApplyOptionalDice() throws Exception {
        var context = context("COC7", """
                {"luck_initial":"70","spot_hidden":"66","additional_skills":"操作 机械42%"}
                """, """
                {"luck_current":"33"}
                """);
        assertEquals("/roll 幸运", check(context, "luck_current").command());
        assertEquals("d100 ≤ 33", CharacterChecks.rollNamed(context, "幸运").formula());
        assertEquals("d100 ≤ 33", CharacterChecks.rollNamed(context, "幸运检定").formula());
        assertEquals("coc 66 hard +1", CharacterChecks.rollNamed(context, "侦查 hard 1").formula());
        assertEquals("coc 42 regular +0", CharacterChecks.rollNamed(context, "操作 机械").formula());
        assertThrows(ApiException.class, () -> CharacterChecks.rollNamed(context, "幸运 hard"));
        assertThrows(ApiException.class, () -> CharacterChecks.rollNamed(context, "未知技能"));
    }

    @Test void namedDndCommandsAcceptTargetAdvantageAndEnglishCheckIds() throws Exception {
        var context = context("DND2024", "{\"wisdom\":\"16\"}", "{}");
        var result = CharacterChecks.rollNamed(context, "察觉 15 adv");
        assertEquals("dnd check 15 +3 adv", result.formula());
        assertEquals("dnd check - +5 dis", CharacterChecks.rollNamed(context, "perception dis 2").formula());
        assertThrows(ApiException.class, () -> CharacterChecks.rollNamed(context, "察觉 15 adv 1 extra"));
    }

    @Test void namedCommandsRejectAmbiguousLabelsAndKeepDistinctChecksAddressable() throws Exception {
        var context = context("COC7", "{\"additional_skills\":\"侦查90%\"}", "{}");
        assertThrows(ApiException.class, () -> CharacterChecks.rollNamed(context, "侦查"));
        assertEquals("coc 90 regular +0", CharacterChecks.rollNamed(context, "extra0").formula());
    }

    private CharacterChecks.Context context(String system, String data, String values) throws Exception {
        JsonNode card = json.readTree(data);
        JsonNode state = json.readTree(values);
        return new CharacterChecks.Context("测试角色", system, 2, 3, card, state);
    }

    private static CharacterChecks.Check check(CharacterChecks.Context context, String id) {
        return CharacterChecks.preview(context).checks().stream().filter(item -> item.id().equals(id)).findFirst().orElseThrow();
    }
}
