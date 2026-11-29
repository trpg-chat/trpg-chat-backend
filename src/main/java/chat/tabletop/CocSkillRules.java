package chat.tabletop;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

final class CocSkillRules {
    static final String PARTS = "coc_skill_parts";
    static final String BASES = "coc_skill_bases";
    static final String RIFLE = "firearms_rifle_shotgun";
    static final Map<String, Integer> MODERN_SKILLS = Map.of("computer_use", 5, "electronics", 1);
    private static final Map<String, String> FIXED_NAMES = Map.of(
            "fighting_brawl", "斗殴", "firearms_handgun", "手枪", RIFLE, "步枪 / 霰弹枪");
    private static final Map<String, String> FIXED_GROUPS = Map.of(
            "fighting_brawl", "fighting_other", "firearms_handgun", "firearms_other", RIFLE, "firearms_other");
    private static final Set<String> MULTI_SLOT_GROUPS = Set.of("fighting_other", "firearms_other", "art_craft", "science", "language_other");
    private static final Pattern CLASSIC = Pattern.compile("19[0-2]\\d|18\\d{2}|古典|经典|經典|煤[气氣][灯燈]|gaslight|victorian|维多利亚|維多利亞|classic", Pattern.CASE_INSENSITIVE);
    private static final Pattern SPACE = Pattern.compile("(?U)\\s+");
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static final Map<String, Map<String, Specialty>> SPECIALTIES = loadSpecialties();
    private static final Map<String, Map<String, String>> ALIASES = loadAliases();

    private record Specialty(String name, int base) {}
    record SpecialtyRecord(String key, String name, Integer score, int rank, boolean present) {}
    record SpecialtySelection(Map<String, String> identities, Map<String, List<SpecialtyRecord>> records,
                              Map<String, SpecialtyRecord> sources) {
        String sourceKey(String key) {
            String id = identities.get(key);
            return id == null ? key : sources.get(id).key();
        }
        String checkKey(String key) {
            String id = identities.get(key);
            return id != null && FIXED_NAMES.containsKey(id) ? id : sourceKey(key);
        }
        List<SpecialtyRecord> copies(String key) {
            String id = identities.get(key);
            return id == null ? List.of() : records.get(id);
        }
        boolean redundant(String key) { return !key.equals(sourceKey(key)); }
    }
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

    private static Map<String, Map<String, String>> loadAliases() {
        try (var input = Objects.requireNonNull(CocSkillRules.class.getResourceAsStream("/coc/specialty-aliases.json"))) {
            var groups = new HashMap<String, Map<String, String>>();
            for (var group : JSON.readTree(input).properties()) {
                var lookup = new HashMap<String, String>();
                for (var entry : group.getValue().properties()) {
                    String name = entry.getKey();
                    lookup.put(normalize(name), name);
                    for (var alias : entry.getValue()) lookup.put(normalize(alias.textValue()), name);
                }
                groups.put(group.getKey(), Map.copyOf(lookup));
            }
            return Map.copyOf(groups);
        } catch (IOException error) {
            throw new IllegalStateException("无法加载 CoC 技能专长别名", error);
        }
    }

    static String normalize(String value) {
        return SPACE.matcher(Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)).replaceAll("");
    }

    static boolean isClassic(String era) {
        return era != null && CLASSIC.matcher(Normalizer.normalize(era, Normalizer.Form.NFKC)).find();
    }

    private static Specialty specialty(String key, String text) {
        return SPECIALTIES.getOrDefault(group(key), Map.of()).get(normalize(text));
    }

    static String specialtyName(String key, String text) {
        Specialty rule = specialty(key, text);
        if (rule != null) return rule.name();
        return ALIASES.getOrDefault(group(key), Map.of()).getOrDefault(normalize(text), text);
    }

    static Integer specialtyBase(String key, String text) {
        if (FIXED_NAMES.containsKey(key)) return null;
        Specialty rule = specialty(key, text);
        return rule == null ? null : rule.base();
    }

    static String group(String key) {
        return FIXED_GROUPS.getOrDefault(key, key.replaceFirst("_(?:two|three)$", ""));
    }

    static boolean multiSlot(String group) { return MULTI_SLOT_GROUPS.contains(group); }

    static String canonicalSpecialty(String key, String name) { return specialtyName(group(key), name); }

    static String specialtyKey(String group, String name) {
        String canonical = specialtyName(group, name);
        for (var fixed : FIXED_NAMES.entrySet()) {
            if (group.equals(FIXED_GROUPS.get(fixed.getKey())) && canonical.equals(fixed.getValue())) return fixed.getKey();
        }
        return group + ":" + normalize(canonical);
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

    static SpecialtySelection selectSpecialties(Function<String, String> value, JsonNode bases, JsonNode parts, JsonNode interests) {
        var identities = new HashMap<String, String>();
        var records = new LinkedHashMap<String, List<SpecialtyRecord>>();
        var sources = new HashMap<String, SpecialtyRecord>();
        // Fixed fields win exact ties, followed by the original workbook slot order.
        for (String group : MULTI_SLOT_GROUPS) {
            var keys = new ArrayList<String>();
            FIXED_GROUPS.forEach((key, fixedGroup) -> { if (group.equals(fixedGroup)) keys.add(key); });
            keys.addAll(List.of(group, group + "_two", group + "_three"));
            for (String key : keys) {
                String name = FIXED_NAMES.getOrDefault(key, Objects.requireNonNullElse(value.apply(key + "_specialty"), "")).strip();
                if (normalize(name).isEmpty()) continue;
                String id = specialtyKey(group, name);
                var recording = recording(key, bases, parts, interests);
                Integer base = CharacterChecks.cocSkillBase(key, value);
                String raw = value.apply(key);
                Integer saved = CharacterChecks.cocCardNumber(raw, 0, 999);
                Integer score = score(key, name, raw, base, recording);
                boolean allocated = recording.base() != null || recording.hasAllocation();
                boolean present = !RIFLE.equals(key) || saved != null || allocated;
                int rank = score == null || !present ? 0 : allocated ? 3 : saved != null && !saved.equals(base) ? 2 : 1;
                var candidate = new SpecialtyRecord(key, name, score, rank, present);
                identities.put(key, id);
                records.computeIfAbsent(id, ignored -> new ArrayList<>()).add(candidate);
                var current = sources.get(id);
                if (current == null || candidate.rank() > current.rank() || candidate.rank() == current.rank()
                        && Objects.requireNonNullElse(candidate.score(), -1) > Objects.requireNonNullElse(current.score(), -1)) {
                    sources.put(id, candidate);
                }
            }
        }
        return new SpecialtySelection(identities, records, sources);
    }

    static Integer score(String key, String name, String raw, Integer base, Recording recording) {
        if (raw == null || raw.isBlank()) {
            Integer recordedBase = recording.base() == null ? base : recording.base();
            if (recordedBase == null && !recording.hasAllocation()) return null;
            int total = Objects.requireNonNullElse(recordedBase, 0) + recording.allocated();
            return total <= 999 ? total : null;
        }
        Integer saved = CharacterChecks.cocCardNumber(raw, 0, 999);
        return saved == null ? null : correctedTotal(key, name, saved, recording);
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
