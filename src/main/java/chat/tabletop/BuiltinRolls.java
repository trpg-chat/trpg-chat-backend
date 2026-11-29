package chat.tabletop;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;
import java.util.function.IntUnaryOperator;
import java.util.regex.Pattern;

/** Bounded, stateless implementations of standard tabletop rule rolls. */
final class BuiltinRolls {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern INTEGER = Pattern.compile("[+-]?[0-9]{1,7}");
    private static final Pattern DAMAGE_TERM = Pattern.compile(
            "\\G\\s*([+-])\\s*(?:([0-9]{0,3})d([0-9]{1,5})|([0-9]{1,7}))\\s*");
    private static final Pattern SANITY_LOSS_DICE = Pattern.compile(
            "(?:[0-9]{0,3}d[0-9]{1,5}|[0-9]{1,7})(?:\\+(?:[0-9]{0,3}d[0-9]{1,5}|[0-9]{1,7}))*");

    private record DamageDice(int count, int sides) {}
    private record PercentileRoll(int value, String candidates) {}
    record CocRoll(RuleDice dice, boolean succeeded) {}
    private record LossAmount(String formula, int maximum) {
        int roll(IntUnaryOperator roller) {
            return formula.contains("d") ? DiceExpression.roll(formula, 0, roller).total() : maximum;
        }
    }

    private BuiltinRolls() {}

    static RuleDice parse(String expression) {
        return parse(expression, BuiltinRolls::rollDie);
    }

    /** The injected roller receives the die size and returns a face in 1..size. */
    static RuleDice parse(String expression, IntUnaryOperator roller) {
        String trimmed = expression.strip();
        String first = trimmed.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
        if (first.equals("fate")) throw ApiException.invalid("Fate 掷骰已停用，规则检定仅支持 CoC 和 D&D");
        if (!first.equals("coc") && !first.equals("dnd")) return null;
        if (trimmed.length() > 256) throw invalid();
        String[] parts = trimmed.toLowerCase(Locale.ROOT).split("\\s+");
        return switch (first) {
            case "coc" -> coc(parts, roller);
            default -> dnd(parts, roller);
        };
    }

    static int rollDie(int sides) {
        return RANDOM.nextInt(sides) + 1;
    }

    static RuleDice luck(int target, boolean armor, IntUnaryOperator roller) {
        var roll = percentileRoll(armor ? 1 : 0, roller);
        boolean success = roll.value() <= target;
        String outcome = (success ? "成功" : "失败") + " · 目标 " + target;
        if (armor) outcome += success ? " · 护甲挡中，按护甲值减伤" : " · 命中未受护甲保护的位置";
        return percentileResult(target, roll, armor ? " · 护甲奖励骰" : "", outcome);
    }

    static RuleDice sanity(int target, int maximum, boolean keyConnection, String loss, IntUnaryOperator roller) {
        LossAmount successLoss = null;
        LossAmount failureLoss = null;
        if (loss != null) {
            String[] amounts = loss.split("/", -1);
            if (amounts.length != 2) throw invalidSanityLoss();
            successLoss = sanityLossAmount(amounts[0]);
            failureLoss = sanityLossAmount(amounts[1]);
        }
        var roll = percentileRoll(keyConnection ? 1 : 0, roller);
        boolean success = roll.value() <= target;
        boolean fumble = isFumble(roll.value(), target);
        String label = fumble ? "大失败" : success ? (roll.value() == 1 ? "大成功" : "成功") : "失败";
        String outcome = label + " · 目标 " + target;
        if (keyConnection) {
            if (success) {
                int rolledRecovery = roller.applyAsInt(6);
                int recovery = Math.min(rolledRecovery, maximum - target);
                String recoveryRoll = recovery == rolledRecovery ? "1d6" : "1d6 掷出 " + rolledRecovery + "，受理智上限限制";
                outcome += " · 建议恢复 " + recovery + " 点理智（" + recoveryRoll + "），并结束不定性疯狂";
            } else {
                outcome += " · 建议扣除 1 点理智，修订并失去关键背景";
            }
        } else if (successLoss != null) {
            LossAmount amount = success ? successLoss : failureLoss;
            int points = fumble ? amount.maximum() : amount.roll(roller);
            outcome += " · 建议扣除 " + points + " 点理智（" + amount.formula() + (fumble ? " 取最大值）" : "）");
        } else if (fumble) {
            outcome += " · 取本次失败理智损失的最大值";
        }
        String detail = keyConnection ? " · 关键背景自助奖励骰"
                : successLoss != null ? " · 理智损失 " + successLoss.formula() + "/" + failureLoss.formula() : "";
        return percentileResult(target, roll, detail, outcome);
    }

    private static LossAmount sanityLossAmount(String raw) {
        String formula = raw.strip().toLowerCase(Locale.ROOT);
        if (formula.length() > 180) throw invalidSanityLoss();
        if (INTEGER.matcher(formula).matches()) {
            int amount = Integer.parseInt(formula);
            if (amount < 0 || amount > 1_000_000) throw invalidSanityLoss();
            return new LossAmount(String.valueOf(amount), amount);
        }
        // CoC loss entries are fixed amounts or sums of dice and nonnegative modifiers.
        // This restricted notation makes rolling each die at its highest face exact.
        formula = formula.replaceAll("\\s*\\+\\s*", "+");
        if (!SANITY_LOSS_DICE.matcher(formula).matches() || !formula.contains("d")) throw invalidSanityLoss();
        return new LossAmount(formula, DiceExpression.roll(formula, 0, IntUnaryOperator.identity()).total());
    }

    private static ApiException invalidSanityLoss() {
        return ApiException.invalid("理智损失使用成功/失败格式，两侧填写非负整数或相加的骰式，例如 0/1d6 或 1/1d4+1");
    }

    private static RuleDice percentileResult(int target, PercentileRoll roll, String detail, String outcome) {
        return new RuleDice("d100 ≤ " + target + detail, roll.candidates(), roll.value(), "克苏鲁的呼唤 7版", "百分骰", outcome);
    }

    private static RuleDice coc(String[] parts, IntUnaryOperator roller) {
        if (parts.length < 2 || parts.length > 4) throw invalid();
        int skill = number(parts[1], 0, 999);
        String difficulty = "regular";
        int bonus = 0;
        if (parts.length >= 3) {
            if (isDifficulty(parts[2])) {
                difficulty = parts[2];
                if (parts.length == 4) bonus = number(parts[3], -2, 2);
            } else {
                if (parts.length != 3) throw invalid();
                bonus = number(parts[2], -2, 2);
            }
        }
        return coc(skill, difficulty, bonus, false, roller).dice();
    }

    static CocRoll coc(int skill, String difficulty, int bonus, boolean opposed, IntUnaryOperator roller) {
        int target = switch (difficulty) { case "hard" -> skill / 2; case "extreme" -> skill / 5; default -> skill; };
        var roll = percentileRoll(bonus, roller);
        int selected = roll.value();
        boolean fumble = isFumble(selected, target);
        String label;
        if (selected == 1) label = "大成功";
        else if (fumble) label = "大失败";
        else if (selected <= skill / 5) label = "极难成功";
        else if (selected <= skill / 2) label = "困难成功";
        else if (selected <= skill) label = "常规成功";
        else label = "失败";
        String requirement = switch (difficulty) { case "hard" -> "困难"; case "extreme" -> "极难"; default -> "常规"; };
        boolean passed = selected == 1 || selected <= target && !fumble;
        String outcome = label + (opposed ? " · 对抗待裁定" : " · " + requirement + "检定" + (passed ? "通过" : "未通过"));
        String formula = "coc " + skill + " " + difficulty + " " + signed(bonus) + (opposed ? " · 对抗" : "");
        String checkName = "技能 " + skill + (opposed ? "" : " · " + requirement);
        return new CocRoll(new RuleDice(formula, roll.candidates(), selected, "克苏鲁的呼唤 7版", checkName, outcome), passed);
    }

    private static boolean isFumble(int selected, int target) {
        return selected == 100 || target < 50 && selected >= 96;
    }

    private static PercentileRoll percentileRoll(int bonus, IntUnaryOperator roller) {
        // One units die is shared by all independent tens dice. Face 10 denotes digit 0.
        int units = roller.applyAsInt(10) % 10;
        var candidates = new ArrayList<String>();
        int selected = bonus < 0 ? 0 : 101;
        for (int i = 0; i <= Math.abs(bonus); i++) {
            int value = roller.applyAsInt(10) % 10 * 10 + units;
            if (value == 0) value = 100;
            candidates.add(String.valueOf(value));
            selected = bonus < 0 ? Math.max(selected, value) : Math.min(selected, value);
        }
        return new PercentileRoll(selected, String.join(",", candidates));
    }

    private static RuleDice dnd(String[] parts, IntUnaryOperator roller) {
        if (parts.length < 2) throw invalid();
        if (parts[1].equals("damage")) return damage(parts, roller);
        if (parts.length < 4 || parts.length > 5) throw invalid();
        String kind = parts[1];
        String check = switch (kind) {
            case "check" -> "属性检定";
            case "save" -> "豁免检定";
            case "attack" -> "攻击检定";
            case "initiative" -> "先攻检定";
            case "death" -> "死亡豁免";
            default -> throw invalid();
        };
        boolean targetProvided = !parts[2].equals("-");
        if (targetProvided && (kind.equals("initiative") || kind.equals("death"))) throw invalid();
        int target = targetProvided ? number(parts[2], 0, 1000000) : 0;
        int modifier = number(parts[3], -1000000, 1000000);
        String mode = parts.length == 5 ? parts[4] : "normal";
        if (!mode.equals("normal") && !mode.equals("adv") && !mode.equals("dis")) throw invalid();
        int first = roller.applyAsInt(20);
        int selected = first;
        String rolls = String.valueOf(first);
        if (!mode.equals("normal")) {
            int second = roller.applyAsInt(20);
            selected = mode.equals("adv") ? Math.max(first, second) : Math.min(first, second);
            rolls += "," + second;
        }
        int total = selected + modifier;
        String outcome;
        if (kind.equals("death")) {
            outcome = selected == 1 ? "累计两次失败" : selected == 20 ? "恢复 1 点生命值"
                    : total >= 10 ? "累计一次成功" : "累计一次失败";
        } else if (kind.equals("initiative")) {
            outcome = "先攻值 " + total;
        } else if (kind.equals("attack") && selected == 1) {
            outcome = "自然 1 · 未命中";
        } else if (kind.equals("attack") && selected == 20) {
            outcome = "自然 20 · 重击命中";
        } else if (!targetProvided) {
            outcome = (kind.equals("attack") ? "攻击值 " : "检定值 ") + total;
        } else {
            outcome = total >= target ? (kind.equals("attack") ? "命中" : "成功")
                    : (kind.equals("attack") ? "未命中" : "失败");
        }
        if (!mode.equals("normal")) outcome += " · 取 " + selected;
        if (targetProvided) check += (kind.equals("attack") ? " AC " : " DC ") + target;
        return new RuleDice("dnd " + kind + " " + parts[2] + " " + signed(modifier) + " " + mode,
                rolls, total, "龙与地下城 2024", check, outcome);
    }

    private static RuleDice damage(String[] parts, IntUnaryOperator roller) {
        if (parts.length < 3) throw invalid();
        boolean critical = parts[parts.length - 1].equals("critical");
        String expression = "+" + String.join(" ", Arrays.copyOfRange(parts, 2, parts.length - (critical ? 1 : 0)));
        var terms = DAMAGE_TERM.matcher(expression);
        var groups = new ArrayList<DamageDice>();
        int count = 0;
        int modifier = 0;
        int consumed = 0;
        while (terms.find()) {
            consumed = terms.end();
            boolean subtract = "-".equals(terms.group(1));
            if (terms.group(3) == null) {
                int value = number(terms.group(4), 0, 1_000_000);
                modifier += subtract ? -value : value;
                continue;
            }
            int groupCount = terms.group(2).isEmpty() ? 1 : number(terms.group(2), 1, 100);
            count += groupCount;
            if (subtract || count > 100) throw invalid();
            groups.add(new DamageDice(critical ? groupCount * 2 : groupCount, number(terms.group(3), 2, 10_000)));
        }
        if (consumed != expression.length() || groups.isEmpty() || Math.abs(modifier) > 1_000_000) throw invalid();
        var rolls = new ArrayList<String>();
        var formula = new ArrayList<String>();
        int total = modifier;
        for (var group : groups) {
            formula.add(group.count() + "d" + group.sides());
            for (int i = 0; i < group.count(); i++) {
                int face = roller.applyAsInt(group.sides());
                rolls.add(String.valueOf(face));
                total += face;
            }
        }
        int damage = Math.max(0, total);
        String detail = String.join("+", formula) + (modifier == 0 ? "" : signed(modifier));
        return new RuleDice("dnd damage " + detail, String.join(",", rolls), damage,
                "龙与地下城 2024", critical ? "重击伤害" : "伤害",
                "造成 " + damage + " 点伤害" + (total < 0 ? "（最低为 0）" : ""));
    }

    private static boolean isDifficulty(String value) {
        return value.equals("regular") || value.equals("hard") || value.equals("extreme");
    }

    private static int number(String value, int min, int max) {
        if (!INTEGER.matcher(value).matches()) throw invalid();
        try {
            int result = Integer.parseInt(value);
            if (result < min || result > max) throw invalid();
            return result;
        } catch (NumberFormatException error) {
            throw invalid();
        }
    }

    private static String signed(int value) { return value >= 0 ? "+" + value : String.valueOf(value); }

    private static ApiException invalid() {
        return ApiException.invalid("请检查规则掷骰格式。CoC 示例 /roll coc 65 hard +1。"
                + "D&D 示例 /roll dnd attack 15 +5 adv、/roll dnd death - 0 或 /roll dnd damage 1d8+2d6+3 critical。"
                + "修正值绝对值最多 1000000，伤害公式最多 100 颗骰，单骰 2 至 10000 面");
    }
}
