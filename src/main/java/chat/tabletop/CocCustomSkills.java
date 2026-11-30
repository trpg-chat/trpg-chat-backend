package chat.tabletop;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class CocCustomSkills {
    static final String FIELD = "coc_custom_skills";
    static final String PRESET_INTEREST = "coc_preset_interest";
    static final String INTEREST_BUDGET = "coc_interest_budget";
    static final String INTEREST_ALLOCATIONS = "coc_interest_allocations";
    private static final Pattern ID = Pattern.compile("[a-z0-9]{1,36}");
    private static final Pattern LINE_BREAK = Pattern.compile("\\R");
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    record Skill(String id, String name, int base, int occupation, int interest, int growth, boolean career) {
        int total() { return base + occupation + interest + growth; }
    }

    private CocCustomSkills() {}

    static List<Skill> read(String serialized) {
        if (serialized == null || serialized.isBlank()) return List.of();
        try {
            var entries = JSON.readTree(serialized);
            if (entries == null || !entries.isArray() || entries.size() > 20) {
                throw ApiException.invalid("最多可添加 20 项自定义技能");
            }
            var skills = new ArrayList<Skill>(entries.size());
            var ids = new HashSet<String>();
            var names = new HashSet<String>();
            for (var entry : entries) {
                String id = entry.path("id").asText("");
                String name = entry.path("name").asText("").strip();
                var base = entry.path("base");
                var occupation = entry.path("occupation");
                var interest = entry.path("interest");
                var growth = entry.path("growth");
                int growthPoints = growth.asInt(0);
                var career = entry.path("career");
                if (!entry.path("id").isTextual() || !ID.matcher(id).matches() || !ids.add(id)
                        || !entry.path("name").isTextual() || name.isEmpty() || name.length() > 80
                        || name.indexOf(0) >= 0 || LINE_BREAK.matcher(name).find() || !names.add(name)
                        || !base.isIntegralNumber() || !base.canConvertToInt()
                        || !occupation.isIntegralNumber() || !occupation.canConvertToInt()
                        || !interest.isIntegralNumber() || !interest.canConvertToInt()
                        || (!growth.isMissingNode() && (!growth.isIntegralNumber() || !growth.canConvertToInt()))
                        || !career.isBoolean()) {
                    throw ApiException.invalid("请填写有效且不重复的自定义技能名称与点数");
                }
                if (base.intValue() < 0 || occupation.intValue() < 0 || interest.intValue() < 0 || growthPoints < 0
                        || (long) base.intValue() + occupation.intValue() + interest.intValue() + growthPoints > 999
                        || (!career.booleanValue() && occupation.intValue() != 0)) {
                    throw ApiException.invalid("技能全值须在 0 至 999 之间，仅职业技能可分配职业加点");
                }
                skills.add(new Skill(id, name, base.intValue(), occupation.intValue(), interest.intValue(), growthPoints, career.booleanValue()));
            }
            return skills;
        } catch (JsonProcessingException invalid) {
            throw ApiException.invalid("自定义技能格式无效");
        }
    }

    static void validate(Map<String, String> data) {
        validate(data, true, Set.of(), null);
    }

    static void validate(Map<String, String> data, boolean allowLegacyPreset, Set<String> ignoredAllocations, Map<String, String> previous) {
        int spent = read(data.get(FIELD)).stream().mapToInt(Skill::interest).sum() + allocatedInterest(data, ignoredAllocations, previous);
        long preset = points(data.get(PRESET_INTEREST));
        String configured = data.get(INTEREST_BUDGET);
        if (configured != null && !configured.isBlank()) {
            long budget = parseBudget(configured);
            if (spent > budget || preset > budget - spent) {
                throw ApiException.invalid("个人兴趣加点超过配置的可用总额");
            }
            return;
        }
        Integer valid = CharacterChecks.cocCardNumber(data.get("int"), 1, 999);
        long intelligence = previous == null ? points(data.get("int")) : valid == null ? 0 : valid;
        long requiredIntelligence = preset / 2 + (preset % 2 + spent + 1) / 2;
        if ((spent > 0 || !allowLegacyPreset) && requiredIntelligence > intelligence) {
            throw ApiException.invalid("个人兴趣加点超过智力 × 2 的可用总额");
        }
    }

    private static int allocatedInterest(Map<String, String> data, Set<String> ignoredAllocations, Map<String, String> previous) {
        String serialized = data.get(INTEREST_ALLOCATIONS);
        if (serialized == null || serialized.isBlank()) return 0;
        try {
            var allocations = JSON.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(serialized);
            if (allocations != null && allocations.isObject()) {
                var oldAllocations = CocSkillRules.metadata(previous == null ? null : previous.get(INTEREST_ALLOCATIONS));
                int total = 0;
                for (var allocation : allocations.properties()) {
                    String key = allocation.getKey();
                    var amount = allocation.getValue();
                    long score = points(data.get(key));
                    boolean preserved = previous != null && score == points(previous.get(key))
                            && amount.equals(oldAllocations.path(key));
                    if (!CharacterChecks.allowsCocInterest(key) || !amount.isIntegralNumber() || !amount.canConvertToInt()
                            || amount.intValue() < 1 || amount.intValue() > 999 || amount.intValue() > score && !preserved) {
                        throw ApiException.invalid("请检查个人兴趣点的技能和加点数值");
                    }
                    if (!ignoredAllocations.contains(key)) total += amount.intValue();
                }
                return total;
            }
        } catch (JsonProcessingException invalid) {
            throw ApiException.invalid("个人兴趣点分配格式无效");
        }
        throw ApiException.invalid("个人兴趣点分配格式无效");
    }

    private static long parseBudget(String input) {
        try {
            long budget = Long.parseLong(input.strip());
            if (budget >= 0) return budget;
        } catch (NumberFormatException invalid) {
            throw ApiException.invalid("个人兴趣点总额须为非负整数");
        }
        throw ApiException.invalid("个人兴趣点总额须为非负整数");
    }

    private static long points(String value) {
        if (value == null || value.isBlank()) return 0;
        try {
            return Math.max(0, new BigDecimal(value.strip()).longValueExact());
        } catch (NumberFormatException | ArithmeticException invalid) {
            return 0;
        }
    }
}
