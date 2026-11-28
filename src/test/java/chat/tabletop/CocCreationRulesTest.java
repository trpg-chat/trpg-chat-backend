package chat.tabletop;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CocCreationRulesTest {
    private static Map<String, String> accountant(int job, int interest, int growth) {
        return new HashMap<>(Map.of("coc_occupation_preset", "cy23-row-4", "int", "40",
                "credit_rating", Integer.toString(job + interest + growth), "occupation_points", "200",
                "coc_skill_parts", "{\"credit_rating\":[" + job + "," + growth + "]}",
                "coc_interest_allocations", interest == 0 ? "{}" : "{\"credit_rating\":" + interest + "}"));
    }

    @Test
    void creditStartsFromOccupationPointsThenAcceptsInterestWithinTheTemplateRange() {
        for (var invalid : java.util.List.of(accountant(0, 0, 0), accountant(0, 30, 0),
                accountant(29, 1, 0), accountant(29, 0, 1), accountant(30, 41, 0)))
            assertThrows(ApiException.class, () -> CocCreationRules.validate(invalid, Map.of()));
        CocCreationRules.validate(accountant(30, 0, 0), Map.of());
        CocCreationRules.validate(accountant(30, 40, 0), Map.of());
        var drifter = accountant(0, 0, 0);
        drifter.put("coc_occupation_preset", "drifter");
        CocCreationRules.validate(drifter, Map.of());
    }

    @Test
    void previousStoredBreakdownAloneCanGrandfatherInterestOnlyCredit() {
        var saved = accountant(0, 30, 0);
        var notes = new HashMap<>(saved);
        notes.put("notes", "编辑其他字段");
        CocCreationRules.validate(notes, saved);
        assertThrows(ApiException.class, () -> CocCreationRules.validate(accountant(1, 29, 0), saved));
        var old = accountant(0, 30, 0);
        old.remove("coc_skill_parts");
        old.put("credit_rating", "31");
        CocCreationRules.validate(accountant(1, 30, 0), old);
    }

    @Test
    void legacyOverrideSurvivesOnlyWhileIntAndIndividualInterestAllocationsMatch() {
        var saved = accountant(30, 10, 0);
        saved.put("int", "3");
        saved.put("coc_interest_budget", "40");
        var standard = new HashMap<>(saved);
        assertThrows(ApiException.class, () -> CocCreationRules.validate(standard, Map.of()));
        standard.remove("coc_interest_budget");
        CocCreationRules.validate(standard, saved);
        assertEquals("40", standard.get("coc_interest_budget"));
        var shifted = new HashMap<>(standard);
        shifted.put("coc_interest_allocations", "{\"credit_rating\":9,\"accounting\":1}");
        shifted.put("accounting", "6");
        shifted.put("credit_rating", "39");
        assertThrows(ApiException.class, () -> CocCreationRules.validate(shifted, saved));
        standard.put("int", "5");
        CocCreationRules.validate(standard, saved);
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
        CocCreationRules.validate(update, old);
        update.put("coc_custom_skills", update.get("coc_custom_skills").replace("a1", "a2"));
        assertThrows(ApiException.class, () -> CocCreationRules.validate(update, old));
    }
}
