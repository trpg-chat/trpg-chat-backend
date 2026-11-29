package chat.tabletop;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

final class CocOccupationRules {
    static final String CHOICES = "coc_career_choices";
    private static final String ATTRIBUTE = "coc_occupation_attribute";
    private static final String FORMULA = "coc_occupation_formula";
    private static final String BUDGET = "occupation_points";
    private static final String GROUP_MARKS = "☆⊙☯※";
    private static final Set<String> CUSTOM_ATTRIBUTES = Set.of("str", "con", "siz", "dex", "app", "int", "pow", "edu", "luck_initial");
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
    private static final Pattern FORMULA_ATTRIBUTES = Pattern.compile("(EDU|STR|DEX|APP|POW)\\*2");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final JsonNode HINTS = readResource("/coc/occupation-specialty-hints.json");
    private static final Map<String, Occupation> OCCUPATIONS = loadOccupations();

    record Occupation(int minimumCredit, int maximumCredit, String formula, JsonNode marks, JsonNode groups) {}

    private CocOccupationRules() {}

    static Occupation find(String id) { return OCCUPATIONS.get(id); }

    private static JsonNode readResource(String resource) {
        try (var input = Objects.requireNonNull(CocOccupationRules.class.getResourceAsStream(resource))) {
            return JSON.readTree(input);
        } catch (IOException error) {
            throw new IllegalStateException("无法加载 CoC 职业规则 " + resource, error);
        }
    }

    private static Map<String, Occupation> loadOccupations() {
        var entries = new HashMap<String, Occupation>();
        for (var row : readResource("/coc/occupations.json").required("occupations")) {
            var credit = row.required("credit");
            var marks = JSON.createObjectNode();
            for (var mark : row.required("marks").properties()) marks.set(normalizeLabel(mark.getKey()), mark.getValue());
            entries.put(row.required("id").textValue(), new Occupation(credit.required(0).intValue(), credit.required(1).intValue(),
                    row.required("formula").textValue(), marks, row.required("groups")));
        }
        return Map.copyOf(entries);
    }

    static void validate(Map<String, String> data, Map<String, String> previous, String preset, String previousPreset,
                         Map<String, Integer> jobs, Map<String, Integer> previousJobs, int customJobs, int previousCustomJobs) {
        Occupation occupation = find(preset);
        boolean samePreset = !previous.isEmpty() && preset.equals(previousPreset);
        Long budget = budget(data, previous, samePreset, occupation);
        int spent = customJobs + jobs.values().stream().mapToInt(Integer::intValue).sum();
        int previousSpent = previousCustomJobs + previousJobs.values().stream().mapToInt(Integer::intValue).sum();
        if (spent > 0 && (budget == null || spent > budget)
                && !(samePreset && spent <= previousSpent && (budget == null || budget.equals(declaredBudget(previous))))) {
            throw ApiException.invalid(budget == null ? "请填写职业点公式需要的属性" : "职业加点超过总额");
        }
        JsonNode choices = CocSkillRules.metadata(data.get(CHOICES));
        JsonNode oldChoices = CocSkillRules.metadata(previous.get(CHOICES));
        if (!samePreset || !choices.equals(oldChoices)) validateChoices(choices, occupation, preset);
        for (var entry : jobs.entrySet()) {
            String key = entry.getKey();
            if (entry.getValue() <= 0 || key.equals("credit_rating")) continue;
            if (!chosen(choices, key) && !fixed(occupation, key)
                    && !(samePreset && entry.getValue() <= previousJobs.getOrDefault(key, 0))) {
                throw ApiException.invalid("「" + CharacterChecks.cocSkillLabel(key) + "」不在当前本职技能内");
            }
        }
        if (occupation == null) return;
        var skills = new HashSet<>(jobs.keySet());
        for (var group : choices) for (var key : group) skills.add(key.asText());
        for (String key : skills) {
            if (!CharacterChecks.cocSkillNeedsSpecialty(key) || jobs.getOrDefault(key, 0) == 0 && !chosen(choices, key)) continue;
            String specialtyField = CharacterChecks.cocSpecialtyField(key);
            String specialty = data.getOrDefault(specialtyField, "").strip();
            boolean grandfathered = samePreset && specialty.equals(previous.getOrDefault(specialtyField, "").strip())
                    && jobs.getOrDefault(key, 0) <= previousJobs.getOrDefault(key, 0)
                    && (!chosen(choices, key) || chosen(oldChoices, key));
            if (grandfathered || groupContains(choices.path("group-4"), key)) continue;
            String hint = hint(occupation, key);
            if (!hint.isEmpty() && !matchesHint(occupation, key, specialty, hint)) {
                throw ApiException.invalid("「" + CharacterChecks.cocSkillLabel(key) + "」的职业专长限于「" + hint + "」");
            }
        }
    }

    private static Long budget(Map<String, String> data, Map<String, String> previous, boolean samePreset, Occupation occupation) {
        String selected = data.getOrDefault(ATTRIBUTE, "").strip();
        String rawFormula = data.getOrDefault(FORMULA, "");
        Long computed;
        if (occupation != null) {
            String formula = occupation.formula();
            var attributes = FORMULA_ATTRIBUTES.matcher(formula.substring(Math.min(formula.length(), 6))).results()
                    .map(match -> match.group(1).toLowerCase(Locale.ROOT)).toList();
            if (!selected.isEmpty() && (!formula.contains("MAX(") || !attributes.contains(selected))) {
                if (!samePreset || !selected.equals(previous.get(ATTRIBUTE))) throw ApiException.invalid("请选择该职业公式允许的属性");
                selected = "";
            }
            Integer edu = CharacterChecks.cocCardNumber(data.get("edu"), 1, 999);
            if (edu == null) computed = null;
            else if (formula.equals("EDU*4")) computed = edu * 4L;
            else {
                var scores = (selected.isEmpty() ? attributes : List.of(selected)).stream()
                        .map(key -> CharacterChecks.cocCardNumber(data.get(key), 1, 999)).toList();
                computed = scores.isEmpty() || scores.contains(null) ? null
                        : edu * 2L + scores.stream().mapToInt(Integer::intValue).max().orElseThrow() * 2L;
            }
        } else {
            if (!selected.isEmpty() && (!samePreset || !selected.equals(previous.get(ATTRIBUTE)))) {
                throw ApiException.invalid("请选择该职业公式允许的属性");
            }
            if (rawFormula.isBlank()) computed = declaredBudget(data);
            else computed = customBudget(data, rawFormula, samePreset && rawFormula.equals(previous.get(FORMULA)));
        }
        Long declared = declaredBudget(data);
        String raw = data.getOrDefault(BUDGET, "").strip();
        if (!raw.isEmpty() && !raw.equals(previous.getOrDefault(BUDGET, "").strip())
                && (declared == null || !declared.equals(computed))) throw ApiException.invalid("职业点总额须与当前职业公式一致");
        return computed;
    }

    static Long declaredBudget(Map<String, String> data) {
        String raw = data.getOrDefault(BUDGET, "").strip();
        if (!raw.matches("[0-9]{1,16}")) return null;
        long value = Long.parseLong(raw);
        return value <= MAX_SAFE_INTEGER ? value : null;
    }

    private static Long customBudget(Map<String, String> data, String source, boolean historical) {
        try {
            JsonNode terms = JSON.readTree(source);
            if (terms == null || !terms.isArray() || terms.isEmpty()) throw ApiException.invalid("自定义职业点公式须至少包含一项属性和倍率");
            long total = 0;
            boolean missing = false;
            for (var term : terms) {
                String attribute = term.path("attribute").asText();
                var multiplier = term.path("multiplier");
                if (!CUSTOM_ATTRIBUTES.contains(attribute) || !multiplier.isIntegralNumber() || !multiplier.canConvertToLong()
                        || multiplier.longValue() < 0 || multiplier.longValue() > MAX_SAFE_INTEGER) {
                    throw ApiException.invalid("请补全自定义职业点公式中的属性和倍率");
                }
                Integer score = CharacterChecks.cocCardNumber(data.get(attribute), 0, 999);
                if (score == null) missing = true;
                else total = Math.addExact(total, Math.multiplyExact(score.longValue(), multiplier.longValue()));
            }
            return !missing && total <= MAX_SAFE_INTEGER ? total : null;
        } catch (ApiException invalid) {
            if (historical) return null;
            throw invalid;
        } catch (JsonProcessingException | ArithmeticException invalid) {
            if (historical) return null;
            throw ApiException.invalid("自定义职业点公式无效或超出范围");
        }
    }

    private static void validateChoices(JsonNode choices, Occupation occupation, String preset) {
        var chosen = new HashSet<String>();
        for (var group : choices.properties()) {
            String id = group.getKey();
            boolean manual = occupation == null && preset.equals("custom") && id.equals("manual");
            int index = id.matches("group-[0-4]") ? id.charAt(6) - '0' : -1;
            int limit = manual ? 256 : occupation == null || index < 0 ? 0 : occupation.groups().path(index).asInt();
            if (limit == 0 || !group.getValue().isArray() || group.getValue().size() > limit) throw ApiException.invalid("职业选修技能组或数量无效");
            for (var entry : group.getValue()) {
                if (entry.isTextual() && entry.textValue().isEmpty()) continue;
                String key = entry.asText();
                if (!entry.isTextual() || !CharacterChecks.allowsCocInterest(key) || key.equals("credit_rating")
                        || key.equals(CocSkillRules.RIFLE) || !chosen.add(key) || !manual && !eligible(occupation, key, index)) {
                    throw ApiException.invalid("职业选修技能不符合当前分组或有重复");
                }
            }
        }
    }

    static boolean chosen(JsonNode choices, String key) {
        for (var group : choices) if (groupContains(group, key)) return true;
        return false;
    }

    private static boolean groupContains(JsonNode group, String key) {
        for (var entry : group) if (entry.isTextual() && entry.textValue().equals(key)) return true;
        return false;
    }

    private static boolean eligible(Occupation occupation, String key, int group) {
        return group == 4 ? !fixed(occupation, key) : mark(occupation, key).indexOf(GROUP_MARKS.charAt(group)) >= 0;
    }

    private static boolean fixed(Occupation occupation, String key) {
        if (occupation == null) return false;
        String mark = mark(occupation, key);
        return !mark.isEmpty() && mark.chars().noneMatch(symbol -> GROUP_MARKS.indexOf(symbol) >= 0)
                && (!key.endsWith("_two") && !key.endsWith("_three") || !hint(occupation, key).isEmpty());
    }

    private static String hint(Occupation occupation, String key) {
        return mark(occupation, key).replaceAll("[★☆⊙☯※]", "").strip();
    }

    private static String mark(Occupation occupation, String key) {
        String group = key.replaceFirst("_(?:two|three)$", "");
        String ordinal = key.endsWith("_two") ? "②" : key.endsWith("_three") ? "③" : "①";
        String label = switch (group) {
            case "art_craft" -> "技艺" + ordinal;
            case "fighting_other" -> "格斗" + ordinal;
            case "firearms_other" -> "射击" + ordinal;
            case "language_other" -> "外语" + ordinal;
            case "science" -> "科学" + ordinal;
            case "computer_use" -> "计算机使用";
            case "electronics" -> "电子学";
            default -> CharacterChecks.cocSkillLabel(key);
        };
        return occupation.marks().path(normalizeLabel(label)).asText();
    }

    private static String normalizeLabel(String label) {
        String normalized = label.strip().replaceFirst("\\s*Ω$", "").replace(':', '：').replaceFirst("：$", "");
        return switch (normalized) {
            case "魅惑" -> "取悦";
            case "侦查" -> "侦察";
            case "图书馆" -> "图书馆使用";
            case "格斗" -> "格斗：斗殴";
            case "射击" -> "射击：手枪";
            default -> normalized;
        };
    }

    private static boolean matchesHint(Occupation occupation, String key, String name, String hint) {
        if (name.isEmpty()) return false;
        if (Set.of("置换", "欧洲", "乐器").contains(hint) || "类".equals(mark(occupation, "art_craft_three"))
                && Set.of("表", "演", "类").contains(hint)) return true;
        String nameId = CocSkillRules.normalize(CocSkillRules.specialtyName(key, name));
        if (nameId.equals(CocSkillRules.normalize(CocSkillRules.specialtyName(key, hint)))) return true;
        for (var alias : HINTS.path(key.replaceFirst("_(?:two|three)$", "")).path(hint)) {
            if (nameId.equals(CocSkillRules.normalize(CocSkillRules.specialtyName(key, alias.textValue())))) return true;
        }
        return false;
    }
}
