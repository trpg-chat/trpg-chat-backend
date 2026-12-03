package chat.tabletop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CocCreationRulesTest {
    private static void validate(Map<String, String> data, Map<String, String> previous) {
        CocCreationRules.validate(data, previous, previous.isEmpty());
    }

    private static Map<String, String> accountant(int job, int interest, int growth) {
        return new HashMap<>(Map.of("coc_occupation_preset", "cy23-row-4", "int", "40", "edu", "50",
                "credit_rating", Integer.toString(job + interest + growth), "occupation_points", "200",
                "coc_skill_parts", "{\"credit_rating\":[" + job + "," + growth + "]}",
                "coc_interest_allocations", interest == 0 ? "{}" : "{\"credit_rating\":" + interest + "}"));
    }

    @Test
    void creditStartsFromOccupationPointsThenAcceptsInterestWithinTheTemplateRange() {
        for (var invalid : java.util.List.of(accountant(0, 0, 0), accountant(0, 30, 0),
                accountant(29, 1, 0), accountant(29, 0, 1), accountant(30, 41, 0)))
            assertThrows(ApiException.class, () -> validate(invalid, Map.of()));
        validate(accountant(30, 0, 0), Map.of());
        validate(accountant(30, 40, 0), Map.of());
        var drifter = accountant(0, 0, 0);
        drifter.put("coc_occupation_preset", "drifter");
        drifter.remove("occupation_points");
        validate(drifter, Map.of());
    }

    @Test
    void previousStoredBreakdownAloneCanGrandfatherInterestOnlyCredit() {
        var saved = accountant(0, 30, 0);
        var notes = new HashMap<>(saved);
        notes.put("notes", "编辑其他字段");
        validate(notes, saved);
        assertThrows(ApiException.class, () -> validate(accountant(1, 29, 0), saved));
        var old = accountant(0, 30, 0);
        old.remove("coc_skill_parts");
        old.put("credit_rating", "31");
        validate(accountant(1, 30, 0), old);
    }

    @Test
    void keeperCreditExceptionAdjustsTheOccupationRangeButKeepsPointAccounting() {
        for (int points : new int[]{12, 80}) {
            var card = accountant(points, 0, 0);
            card.put("coc_credit_kp_exception", "1");
            validate(card, Map.of());
            var standard = new HashMap<>(card);
            standard.remove("coc_credit_kp_exception");
            assertThrows(ApiException.class, () -> validate(standard, card));
        }
        var over = accountant(100, 0, 0);
        over.put("coc_credit_kp_exception", "1");
        assertThrows(ApiException.class, () -> validate(over, Map.of()));
    }

    @Test
    void legacyOverrideSurvivesOnlyWhileIntAndIndividualInterestAllocationsMatch() {
        var saved = accountant(30, 10, 0);
        saved.put("int", "3");
        saved.put("coc_interest_budget", "40");
        var standard = new HashMap<>(saved);
        assertThrows(ApiException.class, () -> validate(standard, Map.of()));
        standard.remove("coc_interest_budget");
        validate(standard, saved);
        assertEquals("40", standard.get("coc_interest_budget"));
        var shifted = new HashMap<>(standard);
        shifted.put("coc_interest_allocations", "{\"credit_rating\":9,\"accounting\":1}");
        shifted.put("accounting", "6");
        shifted.put("credit_rating", "39");
        assertThrows(ApiException.class, () -> validate(shifted, saved));
        standard.put("int", "5");
        validate(standard, saved);
        assertFalse(standard.containsKey("coc_interest_budget"));
    }

    @Test
    void identityOfCustomInterestIsComparedWhileAnUnrelatedRenameIsAllowed() {
        var old = accountant(30, 0, 0);
        old.put("int", "1");
        old.put("coc_interest_budget", "8");
        old.put("coc_custom_skills", "[{\"id\":\"a1\",\"name\":\"旧名\",\"base\":0,\"occupation\":0,\"interest\":8,\"career\":false}]");
        var update = new HashMap<>(old);
        update.put("coc_custom_skills", old.get("coc_custom_skills").replace("旧名", "新名"));
        validate(update, old);
        update.put("coc_custom_skills", update.get("coc_custom_skills").replace("a1", "a2"));
        assertThrows(ApiException.class, () -> validate(update, old));
    }

    @Test void validatesNewCharacteristicsWithoutInvalidatingUnchangedOlderCards() {
        validate(new HashMap<>(Map.of("age", "15", "edu", "4", "app", "95", "luck_initial", "90")), Map.of());
        validate(new HashMap<>(Map.of("age", "12", "movement_base", "6", "luck_initial", "45")), Map.of());
        for (var invalid : Map.of("age", "0", "str", "0", "int", "1e2", "dex", "1000", "luck_initial", "100").entrySet()) {
            assertThrows(ApiException.class, () -> validate(new HashMap<>(Map.of(invalid.getKey(), invalid.getValue())), Map.of()));
        }
        var historical = Map.of("edu", "6e1", "age", "120", "int", "40.0", "credit_rating", "3e1");
        var notes = new HashMap<>(historical);
        notes.put("credit_rating", "30");
        validate(notes, historical);
    }

    @Test void newMythosStartsAtZeroAndOlderCardsCanRecordMythosGrowth() {
        var mythos = new HashMap<>(Map.of("cthulhu_mythos", "8", "coc_skill_parts", "{\"cthulhu_mythos\":[0,8]}"));
        assertThrows(ApiException.class, () -> validate(mythos, Map.of()));
        validate(mythos, Map.of("cthulhu_mythos", "0"));
        mythos.put("coc_skill_parts", "{\"cthulhu_mythos\":[8,0]}");
        assertThrows(ApiException.class, () -> validate(mythos, Map.of("cthulhu_mythos", "0")));
    }

    @Test void existingClassicModernSkillCanBeSavedButNewInvestmentsCannot() {
        var historical = Map.of("era", "煤氣燈 １８９５", "electronics", "42.0");
        var edited = new HashMap<>(Map.of("era", "煤氣燈 １８９５", "electronics", "42", "coc_skill_parts", "{\"electronics\":[0,41]}"));
        validate(edited, historical);
        assertThrows(ApiException.class, () -> validate(edited, Map.of()));
        assertThrows(ApiException.class, () -> validate(edited, Map.of("era", "现代", "electronics", "42.0")));
        edited.put("electronics", "43");
        edited.put("coc_skill_parts", "{\"electronics\":[0,42]}");
        assertThrows(ApiException.class, () -> validate(edited, historical));
    }

    @Test void checksExplicitOccupationFormulaAndSpecialtyChoices() {
        var detective = new HashMap<>(Map.of("coc_occupation_preset", "cy23-row-8", "edu", "40", "str", "20", "dex", "80",
                "credit_rating", "20", "coc_skill_parts", "{\"credit_rating\":[20,0]}", "occupation_points", "120", "coc_occupation_attribute", "str"));
        validate(detective, Map.of());
        detective.put("coc_career_choices", "{\"group-2\":[\"accounting\"]}");
        assertThrows(ApiException.class, () -> validate(detective, Map.of()));
        detective.put("coc_career_choices", "{\"group-2\":[\"charm\"]}");
        validate(detective, Map.of());
        detective.put("coc_occupation_attribute", "pow");
        assertThrows(ApiException.class, () -> validate(detective, Map.of()));
        detective.remove("coc_occupation_attribute");
        detective.put("occupation_points", "240");
        validate(detective, Map.of());

        var engineer = accountant(30, 0, 0);
        engineer.put("coc_occupation_preset", "cy23-row-53");
        engineer.put("science", "11");
        engineer.put("science_specialty", "Engineering");
        engineer.put("coc_skill_parts", "{\"credit_rating\":[30,0],\"science\":[10,0]}");
        validate(engineer, Map.of());
        engineer.put("science_specialty", "Physics");
        assertThrows(ApiException.class, () -> validate(engineer, Map.of()));
    }

    @Test void existingDuplicateRifleDoesNotSpendBudgetTwiceAndNewDuplicatesAreRejected() {
        var duplicate = new HashMap<>(Map.of("occupation", "猎人", "occupation_points", "25", "int", "7",
                "firearms_rifle_shotgun", "60", "firearms_other", "60", "firearms_other_specialty", "Shotgun",
                "coc_career_choices", "{\"manual\":[\"firearms_other\"]}",
                "coc_skill_parts", "{\"firearms_rifle_shotgun\":[22,0],\"firearms_other\":[25,0]}",
                "coc_interest_allocations", "{\"firearms_rifle_shotgun\":13,\"firearms_other\":10}"));
        assertThrows(ApiException.class, () -> validate(duplicate, Map.of()));
        var existing = new HashMap<>(duplicate);
        existing.put("notes", "补充背景");
        validate(existing, duplicate);
        existing.put("dex", "51");
        validate(existing, duplicate);
        existing.put("firearms_rifle_shotgun", "61");
        existing.put("coc_interest_allocations", "{\"firearms_rifle_shotgun\":14,\"firearms_other\":10}");
        validate(existing, duplicate);
        existing.remove("coc_career_choices");
        validate(existing, duplicate);

        var changedDuplicate = new HashMap<>(existing);
        changedDuplicate.put("firearms_other", "59");
        changedDuplicate.put("coc_interest_allocations", "{\"firearms_rifle_shotgun\":14,\"firearms_other\":9}");
        assertThrows(ApiException.class, () -> validate(changedDuplicate, duplicate));
        changedDuplicate.remove("firearms_other_specialty");
        assertThrows(ApiException.class, () -> validate(changedDuplicate, duplicate));
        existing.put("firearms_rifle_shotgun", "59");
        existing.put("coc_interest_allocations", "{\"firearms_rifle_shotgun\":12,\"firearms_other\":10}");
        assertThrows(ApiException.class, () -> validate(existing, duplicate));
    }

    @Test void preservesAnOlderManualSkillTotalBelowRecordedInterest() {
        var historical = Map.of("int", "40", "fighting_other", "3", "fighting_other_specialty", "剑",
                "coc_interest_allocations", "{\"fighting_other\":5}");
        var edited = new HashMap<>(historical);
        edited.put("notes", "编辑其他字段");
        validate(edited, historical);
        assertThrows(ApiException.class, () -> validate(edited, Map.of()));
    }

    @Test void oldSpecialtyCopiesSpendTheirBudgetOnceAndRetainArchivedRecords() {
        var historical = Map.of("occupation", "调查员", "occupation_points", "23", "int", "11", "fighting_other", "52",
                "fighting_other_specialty", "斧頭", "fighting_other_two", "60", "fighting_other_two_specialty", "Axe",
                "coc_career_choices", "{\"manual\":[\"fighting_other\",\"fighting_other_two\"]}",
                "coc_skill_parts", "{\"fighting_other\":[24,0],\"fighting_other_two\":[23,0]}",
                "coc_interest_allocations", "{\"fighting_other\":13,\"fighting_other_two\":22}");
        var edit = new HashMap<>(historical);
        assertThrows(ApiException.class, () -> validate(edit, Map.of()));
        edit.put("notes", "记录线索");
        validate(edit, historical);
        edit.put("int", "12");
        edit.put("fighting_other_two", "61");
        edit.put("coc_interest_allocations", "{\"fighting_other\":13,\"fighting_other_two\":23}");
        validate(edit, historical);
        edit.put("fighting_other", "51");
        assertThrows(ApiException.class, () -> validate(edit, historical));

        var fixed = new HashMap<>(Map.of("fighting_other_three_specialty", "鬥毆", "fighting_other_three", "35"));
        assertThrows(ApiException.class, () -> validate(new HashMap<>(fixed), Map.of()));
        validate(new HashMap<>(fixed), fixed);
    }
}
