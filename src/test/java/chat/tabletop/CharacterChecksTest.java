package chat.tabletop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntUnaryOperator;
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
        var result = CharacterChecks.rollResolved(context,
                new CharacterChecks.Request(2, 3, "san_current", null, null, null, null, null), faces(4, 5)).dice();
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

    @Test void resolvesOfficialBattleAndMathSpecialtyDefaults() throws Exception {
        for (var specialty : Map.of("斧", 15, "Chain Saw", 10, "連枷", 10, "絞索", 15, "矛", 20, "劍", 20, "鞭", 5).entrySet()) {
            var card = json.createObjectNode().put("fighting_other_specialty", specialty.getKey());
            assertEquals(specialty.getValue(), check(context("COC7", card.toString(), "{}"), "fighting_other").value());
        }
        for (var specialty : Map.of("弓術", 15, "噴火器", 10, "Heavy Weapons", 10, "機槍", 10, "步槍 / 霰彈槍", 25, "SMG", 15).entrySet()) {
            var card = json.createObjectNode().put("firearms_other_two_specialty", specialty.getKey());
            String id = specialty.getValue() == 25 ? "firearms_rifle_shotgun" : "firearms_other_two";
            assertEquals(specialty.getValue(), check(context("COC7", card.toString(), "{}"), id).value());
        }
        for (String specialty : new String[]{"数学", "數學", "Mathematics"}) {
            var card = json.createObjectNode().put("science_three_specialty", specialty);
            assertEquals(10, check(context("COC7", card.toString(), "{}"), "science_three").value());
        }
    }

    @Test void correctsOldBaseOnlyWithMatchingSavedBreakdown() throws Exception {
        var card = json.createObjectNode().put("fighting_other_specialty", "剑").put("fighting_other", "20")
                .put("science_specialty", "数学").put("science", "6");
        var context = context("COC7", card.toString(), "{}");
        assertEquals(20, check(context, "fighting_other").value());
        assertEquals(6, check(context, "science").value());
        card.put("coc_skill_parts", "{\"fighting_other\":[15,3],\"science\":[0,0]}")
                .put("coc_interest_allocations", "{\"fighting_other\":2,\"science\":5}");
        context = context("COC7", card.toString(), "{}");
        assertEquals(40, check(context, "fighting_other").value());
        assertEquals(15, check(context, "science").value());
        card.put("coc_skill_bases", "{\"fighting_other\":0}").put("science", "16");
        context = context("COC7", card.toString(), "{}");
        assertEquals(20, check(context, "fighting_other").value());
        assertEquals(16, check(context, "science").value());
    }

    @Test void choosesOneRifleCheckAndAcceptsOldNamedAndStructuredCommands() throws Exception {
        var card = json.createObjectNode().put("firearms_rifle_shotgun", "65")
                .put("firearms_other_specialty", "Shotgun").put("firearms_other_two_specialty", "冲锋枪")
                .put("coc_skill_parts", "{\"firearms_other\":[7,0]}");
        var context = context("COC7", card.toString(), "{}");
        assertEquals(32, check(context, "firearms_rifle_shotgun").value());
        assertEquals(15, check(context, "firearms_other_two").value());
        assertTrue(CharacterChecks.preview(context).checks().stream().noneMatch(item -> item.id().equals("firearms_other")));
        assertEquals("coc 32 hard +1", CharacterChecks.rollNamed(context, "其他射击（Shotgun） hard 1").formula());
        assertEquals("coc 32 regular +0", CharacterChecks.rollNamed(context, "射击：步枪 / 霰弹枪").formula());
        var request = new CharacterChecks.Request(2, 3, "firearms_other", null, null, null, null, null);
        assertEquals("firearms_rifle_shotgun", CharacterChecks.rollResolved(context, request).check().id());
    }

    @Test void resolvesOnlyOneCheckPerSpecialtyAndRetainsLegacyAliases() throws Exception {
        var card = json.createObjectNode().put("fighting_other_specialty", "斧頭").put("fighting_other", "88")
                .put("fighting_other_two_specialty", "Axe").put("fighting_other_two", "45")
                .put("fighting_other_three_specialty", "劍").put("fighting_other_three", "38")
                .put("coc_skill_parts", "{\"fighting_other_two\":[30,0]}")
                .put("science_specialty", "Physics").put("science", "invalid")
                .put("science_two_specialty", "物理學").put("science_two", "27")
                .put("art_craft_specialty", "攝影").put("art_craft", "37")
                .put("art_craft_two_specialty", "Photography").put("art_craft_two", "65")
                .put("language_other_specialty", "英語").put("language_other", "45")
                .put("language_other_two_specialty", "English").put("language_other_two", "60")
                .put("language_own_name", "英语").put("edu", "70")
                .put("fighting_brawl", "25")
                .put("firearms_handgun", "45").put("firearms_other_specialty", "Pistol").put("firearms_other", "59");
        var context = context("COC7", card.toString(), "{}");
        var checks = CharacterChecks.preview(context).checks();
        for (String key : List.of("fighting_other", "science", "art_craft", "language_other", "firearms_other")) {
            assertFalse(checks.stream().anyMatch(item -> item.id().equals(key)));
        }
        assertEquals(45, check(context, "fighting_other_two").value());
        assertEquals(38, check(context, "fighting_other_three").value());
        assertEquals(27, check(context, "science_two").value());
        assertEquals(65, check(context, "art_craft_two").value());
        assertEquals(60, check(context, "language_other_two").value());
        assertEquals(70, check(context, "language_own").value());
        assertEquals("coc 45 hard +1", CharacterChecks.rollNamed(context, "其他格斗（斧頭） hard 1").formula());
        assertEquals("coc 45 regular +0", CharacterChecks.rollNamed(context, "格鬥：斧").formula());
        assertEquals("science:物理学", CharacterChecks.growthIdentity(context, check(context, "science_two")));
        assertEquals("coc 59 regular +0", CharacterChecks.rollNamed(context, "其他射击（Pistol）").formula());
        var handgun = CharacterChecks.rollResolved(context, new CharacterChecks.Request(2, 3, "firearms_other", null, null, null, null, null));
        assertEquals("firearms_handgun", handgun.check().id());
        assertEquals("firearms_handgun", handgun.growthIdentity());

        card.put("fighting_other_three_specialty", "Brawling").put("fighting_other_three", "32")
                .put("coc_skill_parts", "{\"fighting_other_two\":[30,0],\"fighting_other_three\":[32,0]}");
        context = context("COC7", card.toString(), "{}");
        assertEquals(32, check(context, "fighting_brawl").value());
        assertEquals("coc 32 regular +0", CharacterChecks.rollNamed(context, "格斗③（Brawling）").formula());
    }

    @Test void classicDefaultsAreAbsentButSavedInvestmentsAndOlderCommandsWork() throws Exception {
        var classic = context("COC7", "{\"era\":\"煤氣燈 １８９５\",\"computer_use\":\"5\",\"electronics\":\"42.0\"}", "{}");
        assertTrue(CharacterChecks.preview(classic).checks().stream().noneMatch(item -> item.id().equals("computer_use")));
        assertEquals(42, check(classic, "electronics").value());
        var modern = context("COC7", "{\"era\":\"现代\",\"pilot_specialty\":\"船艇\",\"pilot\":\"50\"}", "{}");
        assertEquals(5, check(modern, "computer_use").value());
        assertEquals(1, check(modern, "electronics").value());
        assertEquals("coc 15 regular +0", CharacterChecks.rollNamed(modern, "魅惑").formula());
        assertEquals("coc 15 regular +0", CharacterChecks.rollNamed(modern, "取悦").formula());
        assertEquals("coc 20 regular +0", CharacterChecks.rollNamed(modern, "驾驶汽车").formula());
        assertEquals("coc 50 regular +0", CharacterChecks.rollNamed(modern, "驾驶：飞行器（船艇）").formula());
        assertEquals("coc 50 regular +0", CharacterChecks.rollNamed(modern, "驾驶：船艇").formula());
    }

    @Test void sanityChecksUseMythosCapAndInterpretOlderNumericAttributes() throws Exception {
        var context = context("COC7", "{\"cthulhu_mythos\":\"20\",\"str\":\"1e2\",\"dex\":\"5.3e1\"}",
                "{\"san_current\":\"90\"}");
        assertEquals(100, check(context, "str").value());
        assertEquals(26, check(context, "dodge").value());
        assertEquals("d100 ≤ 79", CharacterChecks.rollNamed(context, "理智").formula());
        var retired = context("COC7", "{\"cthulhu_mythos\":\"100\"}", "{\"san_current\":\"90\"}");
        assertEquals("d100 ≤ 0", CharacterChecks.rollNamed(retired, "理智").formula());
    }

    @Test void namedSanityRollSelectsTheCorrectLossAndMaximizesFumbles() throws Exception {
        var context = context("COC7", "{}", "{\"san_current\":\"45\"}");
        assertEquals("成功 · 目标 45 · 建议扣除 2 点理智（1d6）", CharacterChecks.rollNamedResolved(context,
                "理智 1D6 / 2d4 + 1", faces(2, 1, 2)).dice().outcome());
        assertEquals("失败 · 目标 45 · 建议扣除 6 点理智（2d4+1）", CharacterChecks.rollNamedResolved(context,
                "理智 1D6 / 2d4 + 1", faces(4, 7, 2, 3)).dice().outcome());
        assertEquals("大失败 · 目标 45 · 建议扣除 9 点理智（2d4+1 取最大值）", CharacterChecks.rollNamedResolved(context,
                "理智 1D6 / 2d4 + 1", faces(7, 9)).dice().outcome());
        assertEquals("大失败 · 目标 45 · 取本次失败理智损失的最大值", CharacterChecks.rollNamedResolved(context,
                "理智", faces(10, 10)).dice().outcome());
        assertEquals("大成功 · 目标 45", CharacterChecks.rollNamedResolved(context, "理智", faces(1, 10)).dice().outcome());

        var highSanity = context("COC7", "{}", "{\"san_current\":\"50\"}");
        assertEquals("失败 · 目标 50 · 建议扣除 3 点理智（1d6）", CharacterChecks.rollNamedResolved(highSanity,
                "理智 0/1d6", faces(7, 9, 3)).dice().outcome());
    }

    @Test void specialPercentileContextsUseExactlyOneBonusDie() throws Exception {
        var context = context("COC7", "{}", "{\"san_current\":\"45\",\"luck_current\":\"50\"}");
        var selfHelp = CharacterChecks.rollNamedResolved(context, "理智 key-connection", faces(5, 9, 4, 3));
        assertEquals(1, selfHelp.bonusDice());
        assertEquals("95,45", selfHelp.dice().rolls());
        assertEquals("成功 · 目标 45 · 建议恢复 3 点理智（1d6），并结束不定性疯狂", selfHelp.dice().outcome());
        var failedSelfHelp = CharacterChecks.rollNamedResolved(context, "理智 key-connection", faces(5, 9, 5));
        assertEquals("失败 · 目标 45 · 建议扣除 1 点理智，修订并失去关键背景", failedSelfHelp.dice().outcome());
        var capped = context("COC7", "{\"cthulhu_mythos\":\"20\"}", "{\"san_current\":\"78\"}");
        assertEquals("成功 · 目标 78 · 建议恢复 1 点理智（1d6 掷出 3，受理智上限限制），并结束不定性疯狂",
                CharacterChecks.rollNamedResolved(capped, "理智 key-connection", faces(5, 9, 4, 3)).dice().outcome());
        var armorRequest = json.readValue("""
                {"cardRevision":2,"stateRevision":3,"checkId":"luck_current","checkContext":"armor"}
                """, CharacterChecks.Request.class);
        var armor = CharacterChecks.rollResolved(context, armorRequest, faces(5, 9, 4));
        assertEquals(1, armor.bonusDice());
        assertEquals("95,45", armor.dice().rolls());
        assertEquals("成功 · 目标 50 · 护甲挡中，按护甲值减伤", armor.dice().outcome());
        assertEquals("失败 · 目标 50 · 命中未受护甲保护的位置", CharacterChecks.rollNamedResolved(context,
                "幸运 armor", faces(5, 9, 5)).dice().outcome());
        assertEquals("失败 · 目标 50", CharacterChecks.rollNamedResolved(context, "幸运", faces(5, 9)).dice().outcome());
    }

    @Test void rejectsIncompatibleCheckOptionsBeforeRolling() throws Exception {
        var coc = context("COC7", "{}", "{\"san_current\":\"45\",\"luck_current\":\"50\"}");
        var dnd = context("DND2024", "{}", "{}");
        assertThrows(ApiException.class, () -> CharacterChecks.rollResolved(coc,
                new CharacterChecks.Request(2, 3, "san_current", null, "hard", null, null, null), faces()));
        assertThrows(ApiException.class, () -> CharacterChecks.rollResolved(coc,
                new CharacterChecks.Request(2, 3, "san_current", null, null, -1, null, null), faces()));
        assertThrows(ApiException.class, () -> CharacterChecks.rollResolved(coc,
                new CharacterChecks.Request(2, 3, "luck_current", null, null, null, null, null, "keyConnection", null, null), faces()));
        assertThrows(ApiException.class, () -> CharacterChecks.rollResolved(coc,
                new CharacterChecks.Request(2, 3, "san_current", null, null, null, null, null, "keyConnection", "0/1d6", null), faces()));
        assertThrows(ApiException.class, () -> CharacterChecks.rollResolved(coc,
                new CharacterChecks.Request(2, 3, "spot_hidden", 65, null, null, null, null), faces()));
        assertThrows(ApiException.class, () -> CharacterChecks.rollResolved(dnd,
                new CharacterChecks.Request(2, 3, "initiative", null, null, -1, null, null), faces()));
        for (String invalid : new String[]{"理智 0/101d6", "理智 0/1d10001", "理智 0/2d8/2", "理智 1d6/", "理智 -1/1d6", "幸运 +1"}) {
            assertThrows(ApiException.class, () -> CharacterChecks.rollNamedResolved(coc, invalid, faces()), invalid);
        }
    }

    @Test void acceptsNeutralPercentileParametersSentByTheOriginalLinkedCheckForm() throws Exception {
        var context = context("COC7", "{}", "{\"san_current\":\"45\",\"luck_current\":\"50\"}");
        var request = json.readValue("""
                {"cardRevision":2,"stateRevision":3,"checkId":"san_current","difficulty":"regular","bonusDice":0}
                """, CharacterChecks.Request.class);
        var result = CharacterChecks.rollResolved(context, request, faces(5, 4));
        assertEquals("d100 ≤ 45", result.dice().formula());
        assertEquals("成功 · 目标 45", result.dice().outcome());
        assertEquals(0, result.bonusDice());
    }

    @Test void opposedChecksKeepTheirLevelAndDoNotTreatDeclaredDifficultyAsAContest() throws Exception {
        var context = context("COC7", "{\"spot_hidden\":\"65\"}", "{}");
        var result = CharacterChecks.rollNamedResolved(context, "侦查 +1 对抗", faces(7, 9, 2));
        assertTrue(result.opposed());
        assertTrue(result.succeeded());
        assertEquals(1, result.bonusDice());
        assertEquals("coc 65 regular +1 · 对抗", result.dice().formula());
        assertEquals("困难成功 · 对抗待裁定", result.dice().outcome());
        assertFalse(CharacterChecks.rollNamedResolved(context, "侦查", faces(7, 2)).opposed());
        assertFalse(CharacterChecks.rollNamedResolved(context, "侦查 hard", faces(7, 9)).succeeded());
        assertThrows(ApiException.class, () -> CharacterChecks.rollNamedResolved(context, "侦查 hard opposed", faces()));
    }

    @Test void keepsGrowthIdentityAcrossSpecialtySlotsAndUsesTheCurrentCreditRating() throws Exception {
        var before = context("COC7", """
                {"science_specialty":"Mathematics","edu":"60","language_own_name":"英语","credit_rating":"26"}
                """, "{}");
        var after = context("COC7", """
                {"science_specialty":"物理学","science_two_specialty":"數學","language_other_three_specialty":"英语","credit_rating":"26"}
                """, "{\"credit_rating_current\":\"0\"}");
        assertEquals("science:数学", CharacterChecks.growthIdentity(before, check(before, "science")));
        assertEquals("science:数学", CharacterChecks.growthIdentity(after, check(after, "science_two")));
        assertEquals("science:数学", CharacterChecks.growthIdentity("science_three", "科学③（Mathematics）"));
        assertEquals("science:物理学", CharacterChecks.growthIdentity(after, check(after, "science")));
        assertEquals("language_other:英语", CharacterChecks.rollNamedResolved(before, "母语", faces(2, 1)).growthIdentity());
        assertEquals("language_other:英语", CharacterChecks.growthIdentity(after, check(after, "language_other_three")));
        assertEquals("/roll 母语", check(before, "language_own").command());
        assertEquals(26, check(before, "credit_rating").value());
        assertEquals(0, check(after, "credit_rating").value());
        assertEquals("coc 0 regular +0", CharacterChecks.rollNamedResolved(after, "信用评级", faces(2, 1)).dice().formula());
    }

    @Test void boundsImportedSpecialtyIdentityWithoutCollidingOnTruncatedLabels() throws Exception {
        String prefix = "技".repeat(1000);
        var card = json.createObjectNode().put("art_craft_specialty", prefix + "一")
                .put("art_craft_two_specialty", prefix + "一").put("art_craft_three_specialty", prefix + "二");
        var context = context("COC7", card.toString(), "{}");
        String identity = CharacterChecks.growthIdentity(context, check(context, "art_craft"));
        assertTrue(identity.matches("art_craft#sha256:[0-9a-f]{64}"));
        var duplicate = new CharacterChecks.Request(2, 3, "art_craft_two", null, null, null, null, null);
        assertEquals(identity, CharacterChecks.rollResolved(context, duplicate).growthIdentity());
        assertNotEquals(identity, CharacterChecks.growthIdentity(context, check(context, "art_craft_three")));
    }

    private CharacterChecks.Context context(String system, String data, String values) throws Exception {
        JsonNode card = json.readTree(data);
        JsonNode state = json.readTree(values);
        return new CharacterChecks.Context("测试角色", system, 2, 3, card, state);
    }

    private static CharacterChecks.Check check(CharacterChecks.Context context, String id) {
        return CharacterChecks.preview(context).checks().stream().filter(item -> item.id().equals(id)).findFirst().orElseThrow();
    }

    private static IntUnaryOperator faces(int... values) {
        var index = new AtomicInteger();
        return sides -> {
            int face = values[index.getAndIncrement()];
            assertTrue(face > 0 && face <= sides);
            return face;
        };
    }
}
