package chat.tabletop;

import java.security.SecureRandom;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

record DiceRoll(String formula, String rolls, int total) {
    private static final Pattern COMMAND = Pattern.compile("/roll(?:\\s+|$)", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern FORMULA = Pattern.compile("([0-9]{0,3})d([0-9]{1,5})(?:\\s*([+-])\\s*([0-9]{1,7}))?",
            Pattern.CASE_INSENSITIVE);
    private static final SecureRandom RANDOM = new SecureRandom();

    static String commandExpression(String body) {
        var command = COMMAND.matcher(body);
        return command.lookingAt() ? body.substring(command.end()) : null;
    }

    static DiceRoll parseExpression(String text) {
        var expression = FORMULA.matcher(text);
        if (!expression.matches()) {
            String formula = text.toLowerCase(Locale.ROOT);
            if (formula.contains("modifier")) throw ApiException.invalid("普通掷骰请直接填写数值修正");
            var calculated = DiceExpression.roll(formula, 0);
            return new DiceRoll(formula, calculated.rolls(), calculated.total());
        }
        int count = expression.group(1).isEmpty() ? 1 : Integer.parseInt(expression.group(1));
        int sides = Integer.parseInt(expression.group(2));
        int modifier = expression.group(4) == null ? 0 : Integer.parseInt(expression.group(4));
        if (count < 1 || count > 100 || sides < 2 || sides > 10000 || modifier > 1000000) throw invalid();
        if ("-".equals(expression.group(3))) modifier = -modifier;

        var results = RANDOM.ints(count, 1, sides + 1).boxed().toList();
        int total = results.stream().mapToInt(Integer::intValue).sum() + modifier;
        String formula = count + "d" + sides;
        if (modifier > 0) formula += "+" + modifier;
        if (modifier < 0) formula += modifier;
        return new DiceRoll(formula, results.stream().map(String::valueOf).collect(Collectors.joining(",")), total);
    }

    private static ApiException invalid() {
        return ApiException.invalid("掷骰格式如 /roll d20 或 /roll 2d6+3。支持 1 至 100 个骰子、2 至 10000 面及绝对值不超过 1000000 的修正值");
    }
}
