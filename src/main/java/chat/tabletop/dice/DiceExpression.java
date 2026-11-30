package chat.tabletop.dice;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.IntUnaryOperator;

/** Bounded dice arithmetic. Division uses Java integer division, truncating toward zero. */
public final class DiceExpression {
    private static final int MAX_SOURCE_LENGTH = 180;
    private static final int MAX_DEPTH = 32;
    private static final int MAX_DICE = 100;
    private static final int MAX_SIDES = 10_000;
    private static final int MAX_VALUE = 1_000_000_000;
    private static final int MAX_MODIFIER = 1_000_000;
    private static final SecureRandom RANDOM = new SecureRandom();

    private DiceExpression() {}

    public record Result(int total, String rolls) {}

    public static void validate(String formula) {
        new Parser(formula).parse();
    }

    public static Result roll(String formula, int modifier) {
        return roll(formula, modifier, sides -> RANDOM.nextInt(1, sides + 1));
    }

    /** The supplied die returns one value in the inclusive range 1..sides. */
    public static Result roll(String formula, int modifier, IntUnaryOperator die) {
        Node expression = new Parser(formula).parse();
        if (modifier < -MAX_MODIFIER || modifier > MAX_MODIFIER) {
            throw invalid("修正值须在 -1000000 到 1000000 之间");
        }
        Context context = new Context(modifier, die);
        int total = expression.evaluate(context);
        return new Result(total, String.join(",", context.rolls));
    }

    public static final class InvalidExpressionException extends IllegalArgumentException {
        private InvalidExpressionException(String message) {
            super(message);
        }
    }

    private static InvalidExpressionException invalid(String message) {
        return new InvalidExpressionException(message);
    }

    private static int bounded(long value) {
        if (value < -MAX_VALUE || value > MAX_VALUE) {
            throw invalid("计算结果绝对值不能超过 1000000000");
        }
        return (int) value;
    }

    private interface Node {
        int evaluate(Context context);
    }

    private record Constant(int value) implements Node {
        public int evaluate(Context context) { return value; }
    }

    private record Modifier() implements Node {
        public int evaluate(Context context) { return context.modifier; }
    }

    private record Unary(char operator, Node operand) implements Node {
        public int evaluate(Context context) {
            int value = operand.evaluate(context);
            return operator == '-' ? -value : value;
        }
    }

    private record Binary(char operator, Node left, Node right) implements Node {
        public int evaluate(Context context) {
            int first = left.evaluate(context);
            int second = right.evaluate(context);
            return switch (operator) {
                case '+' -> bounded((long) first + second);
                case '-' -> bounded((long) first - second);
                case '*' -> bounded((long) first * second);
                case '/' -> {
                    if (second == 0) throw invalid("除数不能为零");
                    yield bounded(first / second);
                }
                default -> throw new IllegalStateException("Unknown arithmetic operator");
            };
        }
    }

    private record Dice(int count, int sides, char keep, int kept) implements Node {
        public int evaluate(Context context) {
            int[] values = new int[count];
            for (int index = 0; index < count; index++) {
                int value = context.die.applyAsInt(sides);
                if (value < 1 || value > sides) throw invalid("骰子结果超出范围");
                values[index] = value;
                context.rolls.add(Integer.toString(value));
            }
            if (keep != 0) Arrays.sort(values);
            int start = keep == 'h' ? count - kept : 0;
            int end = keep == 'l' ? kept : count;
            int total = 0;
            for (int index = start; index < end; index++) total += values[index];
            return total;
        }
    }

    private static final class Context {
        final int modifier;
        final IntUnaryOperator die;
        final List<String> rolls = new ArrayList<>();

        Context(int modifier, IntUnaryOperator die) {
            this.modifier = modifier;
            this.die = die;
        }
    }

    private static final class Parser {
        private final String source;
        private int position;
        private int diceCount;

        Parser(String source) {
            if (source == null || source.isBlank()) throw invalid("请输入公式");
            if (source.length() > MAX_SOURCE_LENGTH) throw invalid("最多允许 180 个字符");
            this.source = source;
        }

        Node parse() {
            Node result = expression(0);
            skipWhitespace();
            if (position != source.length()) throw invalid("存在未知字符或缺少运算符");
            if (diceCount == 0) throw invalid("公式至少需要一颗骰子");
            return result;
        }

        private Node expression(int depth) {
            Node result = term(depth);
            while (true) {
                if (consume('+')) result = new Binary('+', result, term(depth));
                else if (consume('-')) result = new Binary('-', result, term(depth));
                else return result;
            }
        }

        private Node term(int depth) {
            Node result = unary(depth);
            while (true) {
                if (consume('*')) result = new Binary('*', result, unary(depth));
                else if (consume('/')) result = new Binary('/', result, unary(depth));
                else return result;
            }
        }

        private Node unary(int depth) {
            if (depth > MAX_DEPTH) throw invalid("括号和正负号最多嵌套 32 层");
            if (consume('+')) return new Unary('+', unary(depth + 1));
            if (consume('-')) return new Unary('-', unary(depth + 1));
            return primary(depth);
        }

        private Node primary(int depth) {
            if (consume('(')) {
                Node result = expression(depth + 1);
                if (!consume(')')) throw invalid("缺少右括号");
                return result;
            }
            skipWhitespace();
            if (source.startsWith("modifier", position)) {
                position += "modifier".length();
                return new Modifier();
            }
            if (consume('d')) return dice(1);
            int value = number();
            if (consume('d')) return dice(value);
            return new Constant(value);
        }

        private Node dice(int count) {
            int sides = number();
            if (count < 1 || count > MAX_DICE || diceCount + count > MAX_DICE) {
                throw invalid("公式总骰子数量须为 1 到 100");
            }
            if (sides < 2 || sides > MAX_SIDES) throw invalid("骰子面数须为 2 到 10000");
            diceCount += count;
            char keep = 0;
            int kept = count;
            if (consume('k')) {
                if (consume('h')) keep = 'h';
                else if (consume('l')) keep = 'l';
                else throw invalid("保留骰子请使用 kh 或 kl");
                kept = number();
                if (kept < 1 || kept > count) throw invalid("保留数量须为 1 到骰子数量");
            }
            return new Dice(count, sides, keep, kept);
        }

        private int number() {
            skipWhitespace();
            int start = position;
            int result = 0;
            while (position < source.length()) {
                char digit = source.charAt(position);
                if (digit < '0' || digit > '9') break;
                if (result > (MAX_VALUE - (digit - '0')) / 10) {
                    throw invalid("整数不能超过 1000000000");
                }
                result = result * 10 + digit - '0';
                position++;
            }
            if (start == position) throw invalid("需要整数、骰子、modifier 或括号表达式");
            return result;
        }

        private boolean consume(char expected) {
            skipWhitespace();
            if (position < source.length() && source.charAt(position) == expected) {
                position++;
                return true;
            }
            return false;
        }

        private void skipWhitespace() {
            while (position < source.length() && Character.isWhitespace(source.charAt(position))) position++;
        }
    }
}
