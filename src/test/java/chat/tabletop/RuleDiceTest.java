package chat.tabletop;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class RuleDiceTest {
    @Test
    void keepsOriginalPlainDiceCommandAndFormat() {
        assertNull(DiceRoll.commandExpression("/rolling d20"));
        var roll = DiceRoll.parseExpression(DiceRoll.commandExpression("/ROLL 2d6 + 3"));
        assertEquals("2d6+3", roll.formula());
        assertNull(RuleDice.plain(roll).ruleName());
    }

    @Test
    void cocKeepsCandidatesAndTreatsDoubleZeroAs100() {
        var bonus = builtin("coc 65 hard +1", 10, 10, 3);
        assertEquals("100,30", bonus.rolls());
        assertEquals(30, bonus.total());
        assertEquals("困难成功 · 困难检定通过", bonus.outcome());
        var penalty = builtin("coc 65 hard -1", 10, 10, 3);
        assertEquals(100, penalty.total());
        assertTrue(penalty.outcome().startsWith("大失败"));
    }

    @Test
    void cocFumbleUsesTheActualSuccessThresholdForEachDifficulty() {
        assertEquals("大失败 · 常规检定未通过", builtin("coc 49", 6, 9).outcome());
        assertEquals("失败 · 常规检定未通过", builtin("coc 50", 6, 9).outcome());
        assertEquals("大失败 · 困难检定未通过", builtin("coc 65 hard", 7, 9).outcome());
        assertEquals("大失败 · 极难检定未通过", builtin("coc 150 extreme", 7, 9).outcome());
        assertEquals("常规成功 · 困难检定未通过", builtin("coc 100 hard", 6, 9).outcome());
        assertEquals("困难成功 · 极难检定未通过", builtin("coc 250 extreme", 6, 9).outcome());
        assertEquals("大失败 · 极难检定未通过", builtin("coc 999 extreme", 10, 10).outcome());
        assertEquals("失败 · 困难检定未通过", builtin("coc 65 hard -1", 5, 1, 9).outcome());
        assertEquals("大失败 · 困难检定未通过", builtin("coc 65 hard -1", 7, 2, 9).outcome());
        assertEquals("困难成功 · 困难检定通过", builtin("coc 65 hard +1", 7, 2, 9).outcome());
        assertEquals("常规成功 · 极难检定未通过", builtin("coc 65 extreme", 1, 4).outcome());
    }

    @Test
    void dndNaturalResultsDependOnCheckType() {
        assertEquals("自然 1 · 未命中", builtin("dnd attack 10 +9", 1).outcome());
        assertEquals("成功", builtin("dnd check 10 +9", 1).outcome());
        assertEquals("失败", builtin("dnd save 25 0", 20).outcome());
        assertEquals("自然 20 · 重击命中 · 取 20", builtin("dnd attack 25 0 adv", 4, 20).outcome());
        assertEquals("累计一次成功", builtin("dnd death - +2", 8).outcome());
        assertEquals("累计两次失败", builtin("dnd death - +10", 1).outcome());
        assertEquals("恢复 1 点生命值", builtin("dnd death - -20", 20).outcome());
    }

    @Test
    void criticalDamageDoublesEveryDiceGroupAndAddsModifierOnce() {
        var critical = builtin("dnd damage 1d8 + 2d6 + 3 critical", 8, 7, 6, 5, 4, 3);
        assertEquals("dnd damage 2d8+4d6+3", critical.formula());
        assertEquals("8,7,6,5,4,3", critical.rolls());
        assertEquals(36, critical.total());
        assertEquals(0, builtin("dnd damage 1d4-5", 4).total());
        assertThrows(ApiException.class, () -> builtin("dnd damage 50d6+51d8 critical"));
        assertThrows(ApiException.class, () -> builtin("dnd damage 1d8 2d6"));
    }

    @Test
    void fateCommandsAreNoLongerAvailable() {
        assertThrows(ApiException.class, () -> builtin("fate 3 +2"));
    }

    @Test
    void customArithmeticKeepsDiceAndAppliesIntegerMath() {
        var next = new AtomicInteger();
        int[] faces = {1, 20, 4, 2, 6};
        var roll = DiceExpression.roll("(2d20kh1 + modifier) / 3 - 3d6kl1", -4,
                sides -> faces[next.getAndIncrement()]);
        assertEquals("1,20,4,2,6", roll.rolls());
        assertEquals(3, roll.total());
        assertEquals(-1, DiceExpression.roll("(d2-5)/2", 0, sides -> 2).total());
    }

    @Test
    void customArithmeticRejectsInvalidSyntaxAndBoundsItsEvaluation() {
        assertDoesNotThrow(() -> DiceExpression.validate("d6 / (d2 - 1)"));
        assertThrows(ApiException.class, () -> DiceExpression.roll("d6 / (d2 - 1)", 0, sides -> 1));
        assertThrows(ApiException.class, () -> DiceExpression.roll("d2 * 1000000000", 0, sides -> 2));
        assertThrows(ApiException.class, () -> DiceExpression.validate("60d6 + 50d6"));
        assertThrows(ApiException.class, () -> DiceExpression.validate("2d6kh3"));
        assertThrows(ApiException.class, () -> DiceExpression.validate("d6 + unknown"));
        assertThrows(ApiException.class, () -> DiceExpression.validate("modifier + 1"));
    }

    private static RuleDice builtin(String expression, int... values) {
        var next = new AtomicInteger();
        var roll = BuiltinRolls.parse(expression, sides -> {
            int face = values[next.getAndIncrement()];
            assertTrue(face >= 1 && face <= sides);
            return face;
        });
        assertEquals(values.length, next.get());
        return roll;
    }
}
