package chat.tabletop;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** Rules for the standard editor. Imported character sheets keep their original accounting. */
final class CocCreationRules {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CREDIT = "credit_rating";
    private static final String PRESET = "coc_occupation_preset";
    private static final Map<String, Range> RANGES = loadRanges();
    // Pre-catalog template IDs, also understood by the card editor.
    private static final Map<String, Integer> ALIASES = Map.ofEntries(
            Map.entry("antiquarian",11), Map.entry("artist",15), Map.entry("athlete",17), Map.entry("author",18),
            Map.entry("clergy",25), Map.entry("criminal",35), Map.entry("dilettante",44), Map.entry("doctor",46),
            Map.entry("drifter",47), Map.entry("engineer",53), Map.entry("entertainer",54), Map.entry("farmer",56),
            Map.entry("hacker",27), Map.entry("journalist",67), Map.entry("lawyer",74), Map.entry("librarian",75),
            Map.entry("military-officer",77), Map.entry("missionary",78), Map.entry("musician",81),
            Map.entry("parapsychologist",85), Map.entry("pilot",89), Map.entry("police-detective",91),
            Map.entry("police-officer",92), Map.entry("private-investigator",93), Map.entry("professor",94),
            Map.entry("soldier",106), Map.entry("tribe-member",110), Map.entry("zealot",116));

    private record Range(int min, int max) {}
    private record Credit(int total, int job, int personal, int base, int growth) {}

    private static Map<String, Range> loadRanges() {
        try (var input = Objects.requireNonNull(CocCreationRules.class.getResourceAsStream("/coc/occupations.json"))) {
            var ranges = new HashMap<String, Range>();
            for (var row : JSON.readTree(input).required("occupations")) {
                var range = row.required("credit");
                ranges.put(row.required("id").textValue(), new Range(range.required(0).intValue(), range.required(1).intValue()));
            }
            return Map.copyOf(ranges);
        } catch (IOException error) {
            throw new IllegalStateException("无法加载职业的信用评级范围", error);
        }
    }

    static void validate(Map<String, String> data, Map<String, String> previous) {
        String supplied = data.get(CocCustomSkills.INTEREST_BUDGET);
        String saved = previous.get(CocCustomSkills.INTEREST_BUDGET);
        if (supplied != null && (saved == null || !supplied.strip().equals(saved.strip()))) throw ApiException.invalid("标准车卡的个人兴趣点总额由智力 × 2 自动计算");
        boolean sameInterest = !previous.isEmpty()
                && previous.getOrDefault("int", "").strip().equals(data.getOrDefault("int", "").strip())
                && Objects.equals(previous.get(CocCustomSkills.PRESET_INTEREST), data.get(CocCustomSkills.PRESET_INTEREST))
                && metadata(data, CocCustomSkills.INTEREST_ALLOCATIONS).equals(metadata(previous, CocCustomSkills.INTEREST_ALLOCATIONS))
                && customInterest(data).equals(customInterest(previous));
        if (sameInterest && saved != null) data.put(CocCustomSkills.INTEREST_BUDGET, saved);
        else data.remove(CocCustomSkills.INTEREST_BUDGET);
        CocCustomSkills.validate(data, sameInterest);

        String preset = preset(data);
        var range = RANGES.get(preset);
        var credit = credit(data, false);
        var oldCredit = credit(previous, true);
        if (!previous.isEmpty() && preset.equals(preset(previous)) && oldCredit.equals(credit)) return;
        if (range == null && !preset.equals("custom") && !preset.isEmpty() && !preset.equals(preset(previous)))
            throw ApiException.invalid("请选择可用的职业模板或输入自定义职业");
        if (credit.base() != oldCredit.base() || credit.growth() > oldCredit.growth())
            throw ApiException.invalid("标准车卡的信用评级用职业点和兴趣点填写");
        if (credit.total() != credit.job() + credit.personal() + credit.base() + credit.growth())
            throw ApiException.invalid("信用评级全值与分配点数不符");
        if (range != null && credit.job() < range.min())
            throw ApiException.invalid("信用评级至少需要 " + range.min() + " 个职业点，达到职业下限后可用兴趣点提高");
        int max = range == null ? 99 : range.max();
        if (credit.total() > max) throw ApiException.invalid("信用评级最高为 " + max + "%");
    }

    private static String preset(Map<String, String> data) {
        String id = data.getOrDefault(PRESET, "");
        if (id.isEmpty() && (!data.getOrDefault("occupation", "").isBlank() || !data.getOrDefault("occupation_points", "").isBlank()
                || !data.getOrDefault("occupation_skills", "").isBlank())) return "custom";
        Integer alias = ALIASES.get(id.replaceFirst("-(?:app|dex|pow|str)$", ""));
        return alias == null ? id : "cy23-row-" + alias;
    }

    private static Map<String, Integer> customInterest(Map<String, String> data) {
        var points = new HashMap<String, Integer>();
        for (var skill : CocCustomSkills.read(data.get(CocCustomSkills.FIELD)))
            if (skill.interest() != 0) points.put(skill.id(), skill.interest());
        return points;
    }

    private static JsonNode metadata(Map<String, String> data, String key) {
        String raw = data.get(key);
        if (raw == null || raw.isBlank()) return JSON.createObjectNode();
        try {
            var node = JSON.readTree(raw);
            if (node != null && node.isObject()) return node;
        } catch (JsonProcessingException invalid) {
            // Older sheets may have opaque authoring metadata. Their canonical total remains authoritative.
        }
        return JSON.createObjectNode();
    }

    private static int skillNumber(JsonNode node) {
        if (node.isMissingNode()) return 0;
        if (node.isIntegralNumber() && node.canConvertToInt() && node.intValue() >= 0 && node.intValue() <= 999) return node.intValue();
        throw ApiException.invalid("信用评级点数须为有效整数");
    }

    private static Credit credit(Map<String, String> data, boolean historical) {
        int total;
        String raw = data.getOrDefault(CREDIT, "").strip();
        try { total = raw.isEmpty() ? 0 : Integer.parseInt(raw); }
        catch (NumberFormatException invalid) { throw ApiException.invalid("信用评级须为有效整数"); }
        if (total < 0 || total > 999) throw ApiException.invalid("信用评级须为有效整数");
        var parts = metadata(data, "coc_skill_parts");
        var pair = parts.path(CREDIT);
        int personal = skillNumber(metadata(data, CocCustomSkills.INTEREST_ALLOCATIONS).path(CREDIT));
        int base = skillNumber(metadata(data, "coc_skill_bases").path(CREDIT));
        int job = 0;
        int growth = 0;
        if (!pair.isMissingNode()) {
            if (!pair.isArray() || pair.size() != 2) throw ApiException.invalid("信用评级点数明细无效");
            job = skillNumber(pair.path(0));
            growth = skillNumber(pair.path(1));
            if (historical && total >= job + personal) {
                base = Math.min(base, total - job - personal);
                growth = total - job - personal - base;
            }
        } else if (historical) {
            base = Math.min(base, Math.max(0, total - personal));
            int remaining = Math.max(0, total - base - personal);
            int allocated = 0;
            for (var entry : parts) if (entry.isArray()) allocated += entry.path(0).asInt(0);
            // Same classification as readCocSkillPoints for sheets predating explicit point splits.
            String budget = data.getOrDefault("occupation_points", "").strip();
            if (budget.matches("[0-9]{1,3}") && remaining + allocated <= Integer.parseInt(budget)) job = remaining;
            else growth = remaining;
        }
        return new Credit(total, job, personal, base, growth);
    }
}
