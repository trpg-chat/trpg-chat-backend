package chat.tabletop;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.text.Normalizer;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Pattern;

final class CocSkillRules {
    static final String PARTS = "coc_skill_parts";
    static final String BASES = "coc_skill_bases";
    static final String RIFLE = "firearms_rifle_shotgun";
    static final List<String> FIREARM_SLOTS = List.of("firearms_other", "firearms_other_two", "firearms_other_three");
    static final Map<String, Integer> MODERN_SKILLS = Map.of("computer_use", 5, "electronics", 1);
    private static final Pattern CLASSIC = Pattern.compile("19[0-2]\\d|18\\d{2}|古典|经典|經典|煤[气氣][灯燈]|gaslight|victorian|维多利亚|維多利亞|classic", Pattern.CASE_INSENSITIVE);
    private static final Pattern SPACE = Pattern.compile("(?U)\\s+");
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static final Map<String, Map<String, Specialty>> SPECIALTIES = loadSpecialties();

    private record Specialty(String name, int base) {}
    record Recording(Integer base, Integer occupation, int interest, Integer growth) {
        int allocated() { return (occupation == null ? 0 : occupation) + interest + (growth == null ? 0 : growth); }
        boolean hasAllocation() { return allocated() > 0; }
    }

    private CocSkillRules() {}

    private static Map<String, Map<String, Specialty>> loadSpecialties() {
        try (var input = Objects.requireNonNull(CocSkillRules.class.getResourceAsStream("/coc/specialty-rules.json"))) {
            var groups = new HashMap<String, Map<String, Specialty>>();
            for (var group : JSON.readTree(input).properties()) {
                var lookup = new HashMap<String, Specialty>();
                for (var entry : group.getValue()) {
                    var specialty = new Specialty(entry.required("name").textValue(), entry.required("base").intValue());
                    lookup.put(normalize(specialty.name()), specialty);
                    for (var alias : entry.required("aliases")) lookup.put(normalize(alias.textValue()), specialty);
                }
                groups.put(group.getKey(), Map.copyOf(lookup));
            }
            return Map.copyOf(groups);
        } catch (IOException error) {
            throw new IllegalStateException("无法加载 CoC 技能专长", error);
        }
    }

    static String normalize(String value) {
        return SPACE.matcher(Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)).replaceAll("");
    }

    static boolean isClassic(String era) {
        return era != null && CLASSIC.matcher(Normalizer.normalize(era, Normalizer.Form.NFKC)).find();
    }

    private static Specialty specialty(String key, String text) {
        return SPECIALTIES.getOrDefault(key.replaceFirst("_(?:two|three)$", ""), Map.of()).get(normalize(text));
    }

    static String specialtyName(String key, String text) {
        Specialty rule = specialty(key, text);
        return rule == null ? text : rule.name();
    }

    static Integer specialtyBase(String key, String text) {
        Specialty rule = specialty(key, text);
        return rule == null ? null : rule.base();
    }

    static boolean isRifle(String key, String specialty) {
        return RIFLE.equals(key) || FIREARM_SLOTS.contains(key) && specialtyName(key, specialty).equals("步枪 / 霰弹枪");
    }

    static boolean historicalModernSkill(String key, Integer total, Recording recording) {
        return total != null && !total.equals(MODERN_SKILLS.get(key)) || recording.base() != null || recording.hasAllocation();
    }

    static int correctedTotal(String key, String text, int saved, Recording recording) {
        Integer officialBase = specialtyBase(key, text);
        if (officialBase == null || recording.base() != null || !recording.hasAllocation()) return saved;
        int oldBase = key.startsWith("science") ? 1 : 0;
        int adjusted = officialBase + recording.allocated();
        return saved == oldBase + recording.allocated() && adjusted <= 999 ? adjusted : saved;
    }

    static String rifleSource(Function<String, String> value, JsonNode bases, JsonNode parts, JsonNode interests) {
        String selected = RIFLE;
        int bestPriority = 0;
        int bestScore = 0;
        for (String key : List.of(RIFLE, "firearms_other", "firearms_other_two", "firearms_other_three")) {
            String specialty = Objects.requireNonNullElse(value.apply(key + "_specialty"), "");
            if (!isRifle(key, specialty)) continue;
            Integer total = CharacterChecks.cocCardNumber(value.apply(key), 0, 999);
            var recorded = recording(key, bases, parts, interests);
            if (RIFLE.equals(key) && total == null && recorded.base() == null && recorded.allocated() == 0) continue;
            int priority = recorded.base() != null || recorded.allocated() > 0 ? 3 : total != null && total != 25 ? 2 : 1;
            int score = total == null ? Objects.requireNonNullElse(recorded.base(), 25) + recorded.allocated()
                    : correctedTotal(key, specialty, total, recorded);
            if (priority > bestPriority || priority == bestPriority && score > bestScore) {
                selected = key;
                bestPriority = priority;
                bestScore = score;
            }
        }
        return selected;
    }

    static Integer point(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= 0 && value.intValue() <= 999
                ? value.intValue() : null;
    }

    static Recording recording(String key, JsonNode bases, JsonNode parts, JsonNode interests) {
        JsonNode pair = parts.path(key);
        Integer occupation = pair.isArray() && pair.size() == 2 ? point(pair.path(0)) : null;
        Integer growth = occupation == null ? null : point(pair.path(1));
        Integer interest = point(interests.path(key));
        return new Recording(point(bases.path(key)), growth == null ? null : occupation, interest == null ? 0 : interest, growth);
    }

    static JsonNode metadata(String raw) {
        if (raw != null && !raw.isBlank()) {
            try {
                JsonNode node = JSON.readTree(raw);
                if (node != null && node.isObject()) return node;
            } catch (JsonProcessingException invalid) {
                // Historical cards can lack usable authoring metadata.
            }
        }
        return JSON.createObjectNode();
    }
}
