package chat.tabletop;

record RuleDice(String formula, String rolls, int total, String ruleName, String checkName, String outcome) {
    static RuleDice plain(DiceRoll roll) {
        return new RuleDice(roll.formula(), roll.rolls(), roll.total(), null, null, null);
    }

    String body() {
        String detail = "掷骰 " + formula + " · " + total + "\n逐骰结果 " + rolls.replace(",", "、");
        return ruleName == null ? detail : ruleName + " · " + checkName + "\n" + detail + "\n" + outcome;
    }
}
