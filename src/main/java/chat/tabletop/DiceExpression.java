package chat.tabletop;

import chat.tabletop.dice.DiceExpression.InvalidExpressionException;
import chat.tabletop.dice.DiceExpression.Result;
import java.util.function.IntUnaryOperator;

final class DiceExpression {
    private DiceExpression() {}

    static void validate(String formula) {
        try {
            chat.tabletop.dice.DiceExpression.validate(formula);
        } catch (InvalidExpressionException failure) {
            throw invalid(failure);
        }
    }

    static Result roll(String formula, int modifier) {
        try {
            return chat.tabletop.dice.DiceExpression.roll(formula, modifier);
        } catch (InvalidExpressionException failure) {
            throw invalid(failure);
        }
    }

    static Result roll(String formula, int modifier, IntUnaryOperator die) {
        try {
            return chat.tabletop.dice.DiceExpression.roll(formula, modifier, die);
        } catch (InvalidExpressionException failure) {
            throw invalid(failure);
        }
    }

    private static ApiException invalid(InvalidExpressionException failure) {
        return ApiException.invalid("掷骰公式无效，" + failure.getMessage());
    }
}
