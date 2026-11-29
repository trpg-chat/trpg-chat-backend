package chat.tabletop;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.IntUnaryOperator;
import java.util.regex.Pattern;

/** Resolves linked checks from the latest saved card and session state. */
final class CharacterChecks {
    record Context(String name, String system, int cardRevision, int stateRevision, JsonNode card, JsonNode state) {}
    record Check(String id, String label, String kind, int value) {
        String commandName() {
            if ("language_own".equals(id)) return "母语";
            return "percentile".equals(kind) && label.endsWith("检定") ? label.substring(0, label.length() - 2) : label;
        }

        @JsonProperty("command")
        public String command() {
            String name = commandName();
            return startsWithHan(name) ? "/roll " + name : "/roll card " + id;
        }
    }

    record Preview(int cardRevision, int stateRevision, List<Check> checks) {}
    record Resolved(RuleDice dice, Check check, int bonusDice, String growthIdentity, boolean opposed, boolean succeeded) {
        Resolved(RuleDice dice, Check check, int bonusDice) {
            this(dice, check, bonusDice, CharacterChecks.growthIdentity(check.id(), check.label()), false,
                    dice.outcome() != null && dice.outcome().endsWith("检定通过"));
        }
    }
    record Request(Integer cardRevision, Integer stateRevision, String checkId, Integer target, String difficulty,
                   Integer bonusDice, String advantage, Integer adjustment, String checkContext, String sanityLoss, Boolean opposed) {
        Request(Integer cardRevision, Integer stateRevision, String checkId, Integer target, String difficulty,
                Integer bonusDice, String advantage, Integer adjustment) {
            this(cardRevision, stateRevision, checkId, target, difficulty, bonusDice, advantage, adjustment, null, null, null);
        }
    }
    private record Ability(String key, String label) {}
    private record Skill(String key, String label, Ability ability) {}
    private record CocSkill(String key, String label, Integer base, boolean specialty) {
        CocSkill(String key, String label, int base) { this(key, label, base, false); }
    }

    private static final Pattern EXTRA_SKILL = Pattern.compile("(.{1,80}?)(?<![0-9])([0-9]{1,3})\\s*[%％]");
    private static final String RIFLE_LABEL = "射击：步枪 / 霰弹枪";
    private static final List<String> COC_DIFFICULTIES = List.of("regular", "hard", "extreme");
    private static final List<String> DND_MODES = List.of("normal", "adv", "dis");

    private static final Ability STR = new Ability("strength", "力量");
    private static final Ability DEX = new Ability("dexterity", "敏捷");
    private static final Ability CON = new Ability("constitution", "体质");
    private static final Ability INT = new Ability("intelligence", "智力");
    private static final Ability WIS = new Ability("wisdom", "感知");
    private static final Ability CHA = new Ability("charisma", "魅力");
    private static final List<Ability> ABILITIES = List.of(STR, DEX, CON, INT, WIS, CHA);
    private static final List<Skill> DND_SKILLS = List.of(
            new Skill("acrobatics", "体操", DEX), new Skill("animalHandling", "驯兽", WIS),
            new Skill("arcana", "奥秘", INT), new Skill("athletics", "运动", STR),
            new Skill("deception", "欺瞒", CHA), new Skill("history", "历史", INT),
            new Skill("insight", "洞悉", WIS), new Skill("intimidation", "威吓", CHA),
            new Skill("investigation", "调查", INT), new Skill("medicine", "医药", WIS),
            new Skill("nature", "自然", INT), new Skill("perception", "察觉", WIS),
            new Skill("performance", "表演", CHA), new Skill("persuasion", "游说", CHA),
            new Skill("religion", "宗教", INT), new Skill("sleightOfHand", "巧手", DEX),
            new Skill("stealth", "隐匿", DEX), new Skill("survival", "求生", WIS));
    private static final List<Ability> COC_ABILITIES = List.of(
            new Ability("str", "力量"), new Ability("con", "体质"), new Ability("siz", "体型"),
            new Ability("dex", "敏捷"), new Ability("app", "外貌"), new Ability("int", "智力"),
            new Ability("pow", "意志"), new Ability("edu", "教育"));
    private static final List<CocSkill> COC_SKILLS = List.of(
            new CocSkill("accounting", "会计", 5), new CocSkill("anthropology", "人类学", 1),
            new CocSkill("appraise", "估价", 5), new CocSkill("archaeology", "考古学", 1),
            new CocSkill("cthulhu_mythos", "克苏鲁神话", 0), new CocSkill("history", "历史", 5),
            new CocSkill("law", "法律", 5), new CocSkill("library_use", "图书馆使用", 20),
            new CocSkill("listen", "聆听", 20), new CocSkill("medicine", "医学", 1),
            new CocSkill("natural_world", "博物学", 10), new CocSkill("navigate", "导航", 10),
            new CocSkill("occult", "神秘学", 5), new CocSkill("psychoanalysis", "精神分析", 1),
            new CocSkill("psychology", "心理学", 10), new CocSkill("spot_hidden", "侦查", 25),
            new CocSkill("track", "追踪", 10), new CocSkill("charm", "取悦", 15),
            new CocSkill("climb", "攀爬", 20), new CocSkill("credit_rating", "信用评级", 0),
            new CocSkill("disguise", "乔装", 5), new CocSkill("drive_auto", "汽车驾驶", 20),
            new CocSkill("electrical_repair", "电气维修", 10), new CocSkill("fast_talk", "话术", 5),
            new CocSkill("first_aid", "急救", 30), new CocSkill("intimidate", "恐吓", 15),
            new CocSkill("jump", "跳跃", 20), new CocSkill("locksmith", "锁匠", 1),
            new CocSkill("mechanical_repair", "机械维修", 10), new CocSkill("persuade", "说服", 10),
            new CocSkill("ride", "骑术", 5), new CocSkill("sleight_of_hand", "妙手", 10),
            new CocSkill("stealth", "潜行", 20), new CocSkill("swim", "游泳", 20),
            new CocSkill("throw", "投掷", 20), new CocSkill("computer_use", "计算机使用（现代）", 5),
            new CocSkill("electronics", "电子学（现代）", 1), new CocSkill("fighting_brawl", "格斗：斗殴", 25),
            new CocSkill("firearms_handgun", "射击：手枪", 20), new CocSkill(CocSkillRules.RIFLE, RIFLE_LABEL, 25),
            new CocSkill("fighting_other", "其他格斗", 0, true), new CocSkill("firearms_other", "其他射击", 0, true),
            new CocSkill("language_other", "外语", 1, true), new CocSkill("art_craft", "艺术 / 手艺", 5, true),
            new CocSkill("science", "科学", 1, true), new CocSkill("pilot", "驾驶", 1, true),
            new CocSkill("survival", "生存", 10, true), new CocSkill("art_craft_two", "技艺②", 5, true),
            new CocSkill("art_craft_three", "技艺③", 5, true), new CocSkill("fighting_other_two", "格斗②", 0, true),
            new CocSkill("fighting_other_three", "格斗③", 0, true), new CocSkill("firearms_other_two", "射击②", 0, true),
            new CocSkill("firearms_other_three", "射击③", 0, true), new CocSkill("language_other_two", "外语②", 1, true),
            new CocSkill("language_other_three", "外语③", 1, true), new CocSkill("science_two", "科学②", 1, true),
            new CocSkill("science_three", "科学③", 1, true), new CocSkill("operate_heavy_machinery", "操作重型机械", 1),
            new CocSkill("animal_handling", "动物驯养", 5), new CocSkill("diving", "潜水", 1), new CocSkill("demolitions", "爆破", 1),
            new CocSkill("lip_reading", "读唇", 1), new CocSkill("hypnosis", "催眠", 1), new CocSkill("artillery", "炮术", 1),
            new CocSkill("lore", "学识", 1, true));

    private CharacterChecks() {}

    static boolean allowsCocInterest(String key) {
        return !"cthulhu_mythos".equals(key) && isCocSkill(key);
    }

    static boolean isCocSkill(String key) {
        if ("dodge".equals(key) || "language_own".equals(key)) return true;
        return COC_SKILLS.stream().anyMatch(skill -> skill.key().equals(key));
    }

    static Integer cocSkillBase(String key, Function<String, String> value) {
        if ("dodge".equals(key)) {
            var dex = cocCardNumber(value.apply("dex"), 1, 999);
            return dex == null ? null : dex / 2;
        }
        if ("language_own".equals(key)) return cocCardNumber(value.apply("edu"), 1, 999);
        var specialty = CocSkillRules.specialtyBase(key, Objects.requireNonNullElse(value.apply(key + "_specialty"), ""));
        if (specialty != null) return specialty;
        return COC_SKILLS.stream().filter(skill -> skill.key().equals(key)).map(CocSkill::base).findFirst().orElse(null);
    }

    static boolean cocSkillNeedsSpecialty(String key) {
        return "language_own".equals(key) || COC_SKILLS.stream().anyMatch(skill -> skill.key().equals(key) && skill.specialty());
    }

    static String cocSpecialtyField(String key) { return "language_own".equals(key) ? "language_own_name" : key + "_specialty"; }

    static String growthIdentity(Context context, Check check) {
        String id = check.id();
        if (cocSkillNeedsSpecialty(id)) {
            String specialty = context.card().path(cocSpecialtyField(id)).asText();
            return specialty.isBlank() ? id : specialtyIdentity(id, specialty);
        }
        return growthIdentity(id, check.label());
    }

    static String growthIdentity(String id, String label) {
        if (id.matches("extra[0-9]+") || id.startsWith("legacy:")) return "legacy:" + CocSkillRules.normalize(label);
        if (id.startsWith("custom") && !id.contains(":")) return id + ":" + CocSkillRules.normalize(label);
        if (cocSkillNeedsSpecialty(id)) {
            int start = label.indexOf('（');
            if (start >= 0 && label.endsWith("）")) return specialtyIdentity(id, label.substring(start + 1, label.length() - 1));
        }
        return id;
    }

    private static String specialtyIdentity(String id, String specialty) {
        String group = "language_own".equals(id) ? "language_other" : CocSkillRules.group(id);
        if (CocSkillRules.multiSlot(group)) {
            String canonical = CocSkillRules.specialtyKey(group, specialty);
            if (canonical.length() <= group.length() + 161) return canonical;
        }
        String name = CocSkillRules.normalize(specialty);
        if (name.length() <= 160) return group + ":" + name;
        // Imported names can exceed the maximum indexed text length in PostgreSQL.
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(name.getBytes(StandardCharsets.UTF_8));
            return group + "#sha256:" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    static String canonicalGrowthIdentity(String key) {
        int separator = key.indexOf(':');
        if (separator < 0) return key;
        String group = key.substring(0, separator);
        return CocSkillRules.multiSlot(group) ? CocSkillRules.specialtyKey(group, key.substring(separator + 1)) : key;
    }

    static String cocSkillLabel(String key) {
        return switch (key) {
            case "dodge" -> "闪避";
            case "language_own" -> "母语";
            default -> COC_SKILLS.stream().filter(skill -> skill.key().equals(key)).map(CocSkill::label).findFirst().orElse(key);
        };
    }

    static Preview preview(Context context) {
        var checks = new ArrayList<Check>();
        if ("COC7".equals(context.system())) addCocChecks(context, checks);
        else if ("DND2024".equals(context.system())) addDndChecks(context, checks);
        else throw ApiException.invalid("场次检定仅支持 CoC 7 版和 D&D 2024 角色卡");
        return new Preview(context.cardRevision(), context.stateRevision(), List.copyOf(checks));
    }

    private static void addCocChecks(Context context, List<Check> checks) {
        var card = context.card();
        var state = context.state();
        Integer sanity = number(state, "san_current", 0, 99);
        if (sanity != null) add(checks, "san_current", "理智检定", "percentile", Math.min(sanity, cocSanityMaximum(card.path("cthulhu_mythos").asText())));
        add(checks, "luck_current", "幸运检定", "percentile", number(state, "luck_current", 0, 99));
        for (var ability : COC_ABILITIES) {
            add(checks, ability.key(), ability.label(), "cocAbility", cocCardNumber(card.path(ability.key()).asText(), 1, 999));
        }
        Function<String, String> value = key -> card.path(key).asText();
        boolean classic = CocSkillRules.isClassic(value.apply("era"));
        JsonNode bases = CocSkillRules.metadata(value.apply(CocSkillRules.BASES));
        JsonNode parts = CocSkillRules.metadata(value.apply(CocSkillRules.PARTS));
        JsonNode interest = CocSkillRules.metadata(value.apply(CocCustomSkills.INTEREST_ALLOCATIONS));
        for (String key : List.of("dodge", "language_own")) {
            String label = cocSkillLabel(key);
            String specialty = "language_own".equals(key) ? value.apply(cocSpecialtyField(key)).strip() : "";
            if (!specialty.isEmpty()) label += "（" + singleLine(specialty, 60) + "）";
            add(checks, key, label, "cocSkill", skillScore(card, key, cocSkillBase(key, value),
                    CocSkillRules.recording(key, bases, parts, interest)));
        }
        var specialties = CocSkillRules.selectSpecialties(value, bases, parts, interest);
        for (var skill : COC_SKILLS) {
            String key = skill.key();
            if (!key.equals(specialties.checkKey(key))) continue;
            String source = specialties.sourceKey(key);
            if (!key.equals(source)) {
                var score = skillScore(card, source, cocSkillBase(source, value), CocSkillRules.recording(source, bases, parts, interest));
                add(checks, key, skill.label(), "cocSkill", score);
                continue;
            }
            String specialty = value.apply(key + "_specialty").strip();
            if (skill.specialty() && CocSkillRules.normalize(specialty).isEmpty()) continue;
            var recorded = CocSkillRules.recording(key, bases, parts, interest);
            if (classic && CocSkillRules.MODERN_SKILLS.containsKey(key)
                    && !CocSkillRules.historicalModernSkill(key, cocCardNumber(value.apply(key), 0, 999), recorded)) continue;
            String label = skill.specialty() ? skill.label() + "（" + singleLine(specialty, 60) + "）" : skill.label();
            var base = CocSkillRules.specialtyBase(key, specialty);
            Integer currentCredit = "credit_rating".equals(key) ? number(state, "credit_rating_current", 0, 99) : null;
            add(checks, key, label, "cocSkill", currentCredit == null
                    ? skillScore(card, key, base == null ? skill.base() : base, recorded) : currentCredit);
        }
        var extra = card.path("additional_skills").asText().lines().toList();
        for (int line = 0; line < extra.size(); line++) {
            var match = EXTRA_SKILL.matcher(extra.get(line).strip());
            if (!match.matches()) continue;
            String label = match.group(1).strip().replaceFirst("[：:]+$", "").strip();
            if (!label.isEmpty()) add(checks, "extra" + line, label, "cocSkill", Integer.parseInt(match.group(2)));
        }
        for (var skill : CocCustomSkills.read(card.path(CocCustomSkills.FIELD).asText())) {
            add(checks, "custom" + skill.id(), skill.name(), "cocSkill", skill.total());
        }
    }

    private static void addDndChecks(Context context, List<Check> checks) {
        var card = context.card();
        var state = context.state();
        int proficiency = 2 + (cardNumber(card, "level", 1, 20, 1) - 1) / 4;
        int exhaustionLevel = cardNumber(state, "exhaustion", 0, 6, 0);
        int exhaustion = 2 * exhaustionLevel;
        for (var ability : ABILITIES) {
            int mod = modifier(card, ability) - exhaustion;
            add(checks, ability.key(), ability.label(), "ability", mod);
            int training = "proficient".equals(card.path(ability.key() + "SaveTraining").asText()) ? proficiency : 0;
            add(checks, ability.key() + "Save", ability.label() + "豁免", "save",
                    mod + training + bonus(card, ability.key() + "SaveBonus"));
        }
        for (var skill : DND_SKILLS) {
            int training = switch (card.path(skill.key() + "Training").asText()) {
                case "proficient" -> proficiency;
                case "expertise" -> 2 * proficiency;
                default -> 0;
            };
            add(checks, skill.key(), skill.label(), "skill",
                    modifier(card, skill.ability()) + training + bonus(card, skill.key() + "Bonus") - exhaustion);
        }
        add(checks, "initiative", "先攻", "initiative", modifier(card, DEX) + bonus(card, "initiativeBonus") - exhaustion);
        for (var ability : ABILITIES) {
            if (ability.key().equals(card.path("spellcastingAbility").asText())) {
                add(checks, "spellAttack", "法术攻击", "attack",
                        modifier(card, ability) + proficiency + bonus(card, "spellAttackBonus") - exhaustion);
                break;
            }
        }
        if (exhaustionLevel < 6 && Integer.valueOf(0).equals(number(state, "hitPoints", 0, Integer.MAX_VALUE))
                && cardNumber(state, "deathSaveSuccesses", 0, 3, 0) < 3
                && cardNumber(state, "deathSaveFailures", 0, 3, 0) < 3) {
            add(checks, "death", "死亡豁免", "death", -exhaustion);
        }
    }

    static RuleDice roll(Context context, Request request) {
        return rollResolved(context, request).dice();
    }

    static Resolved rollResolved(Context context, Request request) {
        return rollResolved(context, request, BuiltinRolls::rollDie);
    }

    static Resolved rollResolved(Context context, Request request, IntUnaryOperator roller) {
        if (request == null || request.checkId() == null) throw ApiException.invalid("请选择角色检定");
        var preview = preview(context);
        if (!Integer.valueOf(preview.cardRevision()).equals(request.cardRevision())
                || !Integer.valueOf(preview.stateRevision()).equals(request.stateRevision())) {
            throw new ApiException(409, "卡面或场次状态已更新，请重新核对检定数值");
        }
        String id = request.checkId();
        if ("COC7".equals(context.system())) id = cocSpecialties(context.card()).checkKey(id);
        String checkId = id;
        var check = preview.checks().stream().filter(item -> item.id().equals(checkId)).findFirst()
                .orElseThrow(() -> ApiException.invalid("该角色当前无法使用此检定"));
        return resolve(context, check, request, roller);
    }

    static RuleDice rollNamed(Context context, String expression) {
        return rollNamedResolved(context, expression).dice();
    }

    static Resolved rollNamedResolved(Context context, String expression) {
        return rollNamedResolved(context, expression, BuiltinRolls::rollDie);
    }

    static Resolved rollNamedResolved(Context context, String expression, IntUnaryOperator roller) {
        var specialties = "COC7".equals(context.system()) ? cocSpecialties(context.card()) : null;
        Check matched = null;
        int length = 0;
        boolean ambiguous = false;
        for (var check : preview(context).checks()) {
            for (String label : checkNames(context, check, specialties)) {
                if (!expression.regionMatches(specialties != null, 0, label, 0, label.length())
                        || (expression.length() > label.length() && !Character.isWhitespace(expression.charAt(label.length())))) continue;
                if (label.length() > length) {
                    matched = check;
                    length = label.length();
                    ambiguous = false;
                } else if (label.length() == length && !check.equals(matched)) {
                    ambiguous = true;
                }
            }
        }
        if (matched == null) throw ApiException.invalid("未找到该角色的检定，请在团务中查看可用名称");
        if (ambiguous) throw ApiException.invalid("有多项检定使用这个名称，请在角色卡上区分名称后重试");
        String options = expression.substring(length).strip().toLowerCase(Locale.ROOT);
        return resolve(context, matched, namedRequest(matched, options), roller);
    }

    private static CocSkillRules.SpecialtySelection cocSpecialties(JsonNode card) {
        return CocSkillRules.selectSpecialties(key -> card.path(key).asText(),
                CocSkillRules.metadata(card.path(CocSkillRules.BASES).asText()),
                CocSkillRules.metadata(card.path(CocSkillRules.PARTS).asText()),
                CocSkillRules.metadata(card.path(CocCustomSkills.INTEREST_ALLOCATIONS).asText()));
    }

    private static List<String> checkNames(Context context, Check check, CocSkillRules.SpecialtySelection specialties) {
        List<String> names = new ArrayList<>(List.of(check.id(), check.commandName(), check.label()));
        if (specialties == null) return names;
        for (var record : specialties.copies(check.id())) {
            if (cocSkillNeedsSpecialty(record.key())) {
                names.add(record.key());
                names.add(cocSkillLabel(record.key()) + "（" + singleLine(record.name(), 60) + "）");
            }
            addSpecialtyNames(names, record.key(), record.name());
        }
        switch (check.id()) {
            case "charm" -> names.addAll(List.of("魅惑", "取悅"));
            case "drive_auto" -> names.addAll(List.of("驾驶汽车", "汽車駕駛", "駕駛汽車", "驾车", "駕車"));
            case "pilot" -> {
                String specialty = singleLine(context.card().path("pilot_specialty").asText(), 60);
                names.addAll(List.of("驾驶", "駕駛", "驾驶：" + specialty, "驾驶:" + specialty, "驾驶：飞行器（" + specialty + "）"));
            }
            case CocSkillRules.RIFLE -> names.addAll(List.of("射击：步枪/霰弹枪", "步枪 / 霰弹枪", "步枪/霰弹枪", "步枪", "霰弹枪"));
            case "fighting_brawl" -> names.addAll(List.of("斗殴", "鬥毆"));
            case "firearms_handgun" -> names.addAll(List.of("手枪", "手槍"));
            default -> { }
        }
        return names;
    }

    private static void addSpecialtyNames(List<String> names, String key, String text) {
        String group = CocSkillRules.group(key);
        List<String> labels = switch (group) {
            case "fighting_other" -> List.of("格斗", "格鬥");
            case "firearms_other" -> List.of("射击", "射擊");
            case "art_craft" -> List.of("技艺", "技藝", "艺术 / 手艺");
            case "science" -> List.of("科学", "科學");
            case "language_other" -> List.of("外语", "外語");
            default -> List.of();
        };
        for (String name : List.of(text, CocSkillRules.specialtyName(key, text))) {
            String shown = singleLine(name, 60);
            for (String label : labels) names.addAll(List.of(label + "（" + shown + "）", label + "(" + shown + ")",
                    label + "：" + shown, label + ":" + shown));
        }
    }

    static boolean startsWithHan(String value) {
        return !value.isEmpty() && Character.UnicodeScript.of(value.codePointAt(0)) == Character.UnicodeScript.HAN;
    }

    private static Request namedRequest(Check check, String options) {
        String[] args = options.isEmpty() ? new String[0] : options.split("(?U)\\s+");
        try {
            if ("percentile".equals(check.kind())) {
                String context = null;
                String sanityLoss = null;
                if ("san_current".equals(check.id())) {
                    if (options.equals("key-connection")) context = "keyConnection";
                    else if (!options.isEmpty()) sanityLoss = options;
                } else if (options.equals("armor")) context = "armor";
                else if (!options.isEmpty()) throw namedFormat();
                return new Request(null, null, check.id(), null, null, null, null, null, context, sanityLoss, null);
            }
            if (check.kind().startsWith("coc")) {
                int count = args.length;
                boolean opposed = count > 0 && List.of("opposed", "对抗").contains(args[count - 1]);
                if (opposed) count--;
                int index = 0;
                String difficulty = count > 0 && COC_DIFFICULTIES.contains(args[0]) ? args[index++] : null;
                Integer bonus = index < count ? Integer.valueOf(args[index++]) : null;
                if (index != count) throw namedFormat();
                return new Request(null, null, check.id(), null, difficulty, bonus, null, null, null, null, opposed);
            }
            if (args.length > 3) throw namedFormat();
            int index = 0;
            Integer target = null;
            if (args.length > 0 && !DND_MODES.contains(args[0])) {
                if (!"-".equals(args[index])) target = Integer.valueOf(args[index]);
                index++;
            }
            String advantage = index < args.length ? args[index++] : null;
            Integer adjustment = index < args.length ? Integer.valueOf(args[index++]) : null;
            if (index != args.length || target != null && List.of("initiative", "death").contains(check.kind())) throw namedFormat();
            return new Request(null, null, check.id(), target, null, null, advantage, adjustment);
        } catch (NumberFormatException invalid) {
            throw namedFormat();
        }
    }

    private static ApiException namedFormat() {
        return ApiException.invalid("角色检定格式如 /roll 幸运 armor、/roll 理智 0/1d6、/roll 侦查 hard 1 或 /roll 察觉 15 adv");
    }

    private static Resolved resolve(Context context, Check check, Request request, IntUnaryOperator roller) {
        int bonusDice = bounded(request.bonusDice(), -2, 2);
        boolean opposed = Boolean.TRUE.equals(request.opposed());
        boolean succeeded = false;
        RuleDice dice = switch (check.kind()) {
            case "percentile" -> {
                // The original linked-check form sent regular and 0 even when it hid these inputs.
                boolean defaultDifficulty = request.difficulty() == null || "regular".equals(request.difficulty());
                if (request.target() != null || request.advantage() != null || request.adjustment() != null
                        || !defaultDifficulty || bonusDice != 0 || opposed) throw incompatibleOptions();
                boolean sanity = "san_current".equals(check.id());
                String checkContext = request.checkContext();
                String expected = sanity ? "keyConnection" : "armor";
                if (checkContext != null && !expected.equals(checkContext)) throw incompatibleOptions();
                boolean special = checkContext != null;
                if ((!sanity || special) && request.sanityLoss() != null) throw incompatibleOptions();
                if (special) bonusDice = 1;
                yield sanity ? BuiltinRolls.sanity(check.value(), cocSanityMaximum(context.card().path("cthulhu_mythos").asText()),
                        special, request.sanityLoss(), roller)
                        : BuiltinRolls.luck(check.value(), special, roller);
            }
            case "cocAbility", "cocSkill" -> {
                if (request.target() != null || request.advantage() != null || request.adjustment() != null
                        || request.checkContext() != null || request.sanityLoss() != null) throw incompatibleOptions();
                String difficulty = choice(request.difficulty(), "regular", COC_DIFFICULTIES);
                if (opposed && !"regular".equals(difficulty)) throw ApiException.invalid("对抗检定直接比较双方的成功等级，请省略难度");
                var coc = BuiltinRolls.coc(check.value(), difficulty, bonusDice, opposed, roller);
                succeeded = coc.succeeded();
                yield coc.dice();
            }
            default -> {
                if (request.difficulty() != null || bonusDice != 0 || opposed || request.checkContext() != null
                        || request.sanityLoss() != null) throw incompatibleOptions();
                String kind = switch (check.kind()) {
                    case "ability", "skill" -> "check";
                    default -> check.kind();
                };
                int adjustment = bounded(request.adjustment(), -1000, 1000);
                String mode = choice(request.advantage(), "normal", DND_MODES);
                String target = request.target() == null ? "-" : String.valueOf(bounded(request.target(), 0, 1_000_000));
                yield BuiltinRolls.parse("dnd " + kind + " " + target + " " + (check.value() + adjustment) + " " + mode, roller);
            }
        };
        String detail = switch (check.kind()) {
            case "percentile", "initiative", "death" -> "";
            default -> " · " + dice.checkName();
        };
        return new Resolved(new RuleDice(dice.formula(), dice.rolls(), dice.total(), dice.ruleName(),
                singleLine(context.name(), 80) + " · " + check.label() + detail, dice.outcome()), check, bonusDice,
                "cocSkill".equals(check.kind()) ? growthIdentity(context, check) : null, opposed, succeeded);
    }

    private static ApiException incompatibleOptions() {
        return ApiException.invalid("该角色检定不适用所选参数");
    }

    private static Integer skillScore(JsonNode card, String key, Integer base, CocSkillRules.Recording recording) {
        return CocSkillRules.score(key, card.path(key + "_specialty").asText(), card.path(key).asText(), base, recording);
    }

    static int cocSanityMaximum(String mythos) {
        Integer score = cocCardNumber(mythos, 0, 999);
        return Math.max(0, 99 - (score == null ? 0 : score));
    }

    static Integer cocCardNumber(String raw, int min, int max) {
        if (raw == null || raw.isBlank()) return null;
        try {
            var number = new BigDecimal(raw.strip());
            if (number.compareTo(BigDecimal.valueOf(min)) < 0 || number.compareTo(BigDecimal.valueOf(max)) > 0) return null;
            return number.intValueExact();
        } catch (NumberFormatException | ArithmeticException invalid) {
            return null;
        }
    }

    private static void add(List<Check> checks, String key, String label, String kind, Integer value) {
        if (value != null) checks.add(new Check(key, label, kind, value));
    }

    private static int modifier(JsonNode card, Ability ability) {
        return Math.floorDiv(cardNumber(card, ability.key(), 1, 30, 10) - 10, 2);
    }

    private static int bonus(JsonNode card, String key) {
        return cardNumber(card, key, -1_000_000, 1_000_000, 0);
    }

    private static Integer number(JsonNode values, String key, int min, int max) {
        try {
            int value = Integer.parseInt(values.path(key).asText().strip());
            return value >= min && value <= max ? value : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static int cardNumber(JsonNode values, String key, int min, int max, int fallback) {
        Integer value = number(values, key, min, max);
        return value == null ? fallback : value;
    }

    private static int bounded(Integer value, int min, int max) {
        if (value == null) return 0;
        if (value < min || value > max) throw ApiException.invalid("检定参数超出允许范围");
        return value;
    }

    private static String choice(String value, String fallback, List<String> allowed) {
        if (value == null) return fallback;
        if (!allowed.contains(value)) throw ApiException.invalid("检定选项无效");
        return value;
    }

    private static String singleLine(String value, int max) {
        String clean = value.replaceAll("\\s+", " ").strip();
        return clean.substring(0, clean.offsetByCodePoints(0, Math.min(max, clean.codePointCount(0, clean.length()))));
    }
}
