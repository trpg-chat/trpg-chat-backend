package chat.tabletop;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Rules for the standard editor. Imported character sheets keep their original accounting. */
final class CocCreationRules {
    private static final String CREDIT = "credit_rating";
    private static final String MYTHOS = "cthulhu_mythos";
    private static final String PRESET = "coc_occupation_preset";
    private static final Set<String> CHARACTERISTICS = Set.of("str", "con", "siz", "dex", "app", "int", "pow", "edu");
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

    private record Credit(int total, int job, int personal, int base, int growth) {}

    private record Ledger(Map<String, String> data, JsonNode bases, JsonNode parts, JsonNode interests, JsonNode choices, String rifle) {
        static Ledger of(Map<String, String> data) {
            var bases = metadata(data, CocSkillRules.BASES);
            var parts = metadata(data, CocSkillRules.PARTS);
            var interests = metadata(data, CocCustomSkills.INTEREST_ALLOCATIONS);
            return new Ledger(data, bases, parts, interests, metadata(data, CocOccupationRules.CHOICES),
                    CocSkillRules.rifleSource(data::get, bases, parts, interests));
        }

        Set<String> redundantRifles() {
            var keys = new HashSet<String>();
            if (!rifle.equals(CocSkillRules.RIFLE)) keys.add(CocSkillRules.RIFLE);
            for (String key : CocSkillRules.FIREARM_SLOTS) {
                if (!key.equals(rifle) && CocSkillRules.isRifle(key, specialty(key))) keys.add(key);
            }
            return keys;
        }

        Set<String> rifleRecords() {
            var keys = new HashSet<String>();
            String key = CocSkillRules.RIFLE;
            var fixed = recording(key);
            if (total(key) != null || fixed.hasAllocation() || fixed.base() != null) keys.add(key);
            for (String slot : CocSkillRules.FIREARM_SLOTS) {
                if (CocSkillRules.isRifle(slot, specialty(slot))) keys.add(slot);
            }
            return keys;
        }

        boolean keepsRifleRecord(String key, Ledger prior) {
            String specialtyField = CharacterChecks.cocSpecialtyField(key);
            return Objects.equals(data.get(key), prior.data.get(key))
                    && Objects.equals(data.get(specialtyField), prior.data.get(specialtyField))
                    && parts.path(key).equals(prior.parts.path(key))
                    && bases.path(key).equals(prior.bases.path(key))
                    && interests.path(key).equals(prior.interests.path(key))
                    && prior.choiceGroups(key).containsAll(choiceGroups(key));
        }

        Set<String> choiceGroups(String key) {
            var groups = new HashSet<String>();
            for (var group : choices.properties()) {
                for (var choice : group.getValue()) {
                    if (choice.isTextual() && choice.textValue().equals(key)) groups.add(group.getKey());
                }
            }
            return groups;
        }

        String specialty(String key) { return data.getOrDefault(CharacterChecks.cocSpecialtyField(key), "").strip(); }
        Integer total(String key) { return CharacterChecks.cocCardNumber(data.get(key), 0, 999); }
        CocSkillRules.Recording recording(String key) { return CocSkillRules.recording(key, bases, parts, interests); }
        boolean chosen(String key) { return CocOccupationRules.chosen(choices, key); }

        int base(String key) { return Objects.requireNonNullElse(CharacterChecks.cocSkillBase(key, data::get), 0); }

        CocSkillRules.Recording previousRecording(String key) {
            var recording = recording(key);
            Integer total = total(key);
            if (total == null || CocSkillRules.correctedTotal(key, specialty(key), total, recording) != total) return recording;
            int job = amount(recording.occupation());
            int available = total - job - recording.interest();
            if (available < amount(recording.base())) return recording;
            int base = Math.min(available, recording.base() == null ? base(key) : recording.base());
            return new CocSkillRules.Recording(recording.base() == null && base == base(key) ? null : base,
                    job, recording.interest(), available - base);
        }

        Map<String, Integer> jobs(int credit) {
            var jobs = new HashMap<String, Integer>();
            var redundant = redundantRifles();
            for (var part : parts.properties()) {
                String key = part.getKey();
                int job = amount(recording(key).occupation());
                if (job > 0 && !redundant.contains(key)) jobs.put(key, job);
            }
            if (credit > 0) jobs.put(CREDIT, credit);
            return jobs;
        }
    }

    static void validate(Map<String, String> data, Map<String, String> previous, boolean creating) {
        for (String key : CHARACTERISTICS) validateNumber(data, previous, key, 1, 999);
        validateNumber(data, previous, "age", 15, 9_007_199_254_740_991L);
        validateNumber(data, previous, "luck_initial", 0, 99);
        validateNumber(data, previous, "movement_base", 0, Integer.MAX_VALUE);
        var ledger = Ledger.of(data);
        var prior = Ledger.of(previous);
        String supplied = data.get(CocCustomSkills.INTEREST_BUDGET);
        String saved = previous.get(CocCustomSkills.INTEREST_BUDGET);
        if (supplied != null && (saved == null || !supplied.strip().equals(saved.strip()))) throw ApiException.invalid("标准车卡的个人兴趣点总额由智力 × 2 自动计算");
        boolean sameInterest = !previous.isEmpty()
                && previous.getOrDefault("int", "").strip().equals(data.getOrDefault("int", "").strip())
                && Objects.equals(previous.get(CocCustomSkills.PRESET_INTEREST), data.get(CocCustomSkills.PRESET_INTEREST))
                && ledger.interests.equals(prior.interests)
                && customInterest(data).equals(customInterest(previous));
        if (sameInterest && saved != null) data.put(CocCustomSkills.INTEREST_BUDGET, saved);
        else data.remove(CocCustomSkills.INTEREST_BUDGET);
        validateRifles(ledger, prior);
        CocCustomSkills.validate(data, sameInterest, ledger.redundantRifles(), previous);
        validateSkills(ledger, prior, creating);

        String preset = preset(data);
        String oldPreset = preset(previous);
        var occupation = CocOccupationRules.find(preset);
        if (occupation == null && !preset.equals("custom") && !preset.isEmpty() && !preset.equals(oldPreset))
            throw ApiException.invalid("请选择可用的职业模板或输入自定义职业");
        var credit = credit(ledger, false);
        var oldCredit = credit(prior, true);
        boolean sameCredit = !previous.isEmpty() && preset.equals(oldPreset) && (oldCredit.equals(credit)
                || credit.total() == oldCredit.total() && ledger.parts.path(CREDIT).equals(prior.parts.path(CREDIT))
                && ledger.bases.path(CREDIT).equals(prior.bases.path(CREDIT)) && ledger.interests.path(CREDIT).equals(prior.interests.path(CREDIT)));
        CocOccupationRules.validate(data, previous, preset, oldPreset, ledger.jobs(sameCredit ? oldCredit.job() : credit.job()), prior.jobs(oldCredit.job()),
                customOccupation(data), customOccupation(previous));
        if (sameCredit) return;
        if (credit.base() != oldCredit.base() || credit.growth() > oldCredit.growth())
            throw ApiException.invalid("标准车卡的信用评级用职业点和兴趣点填写");
        if (credit.total() != credit.job() + credit.personal() + credit.base() + credit.growth())
            throw ApiException.invalid("信用评级全值与分配点数不符");
        if (occupation != null && credit.job() < occupation.minimumCredit())
            throw ApiException.invalid("信用评级至少需要 " + occupation.minimumCredit() + " 个职业点，达到职业下限后可用兴趣点提高");
        int max = occupation == null ? 99 : occupation.maximumCredit();
        if (credit.total() > max) throw ApiException.invalid("信用评级最高为 " + max + "%");
    }

    private static void validateNumber(Map<String, String> data, Map<String, String> previous, String key, long minimum, long maximum) {
        String value = data.getOrDefault(key, "").strip();
        if (value.isEmpty() || value.equals(previous.getOrDefault(key, "").strip())) return;
        try {
            if (!value.matches("[0-9]+")) throw new NumberFormatException();
            long score = Long.parseLong(value);
            if (score >= minimum && score <= maximum) return;
        } catch (NumberFormatException invalid) {
            // The range error covers non-integers and overflow.
        }
        if (key.equals("age")) throw ApiException.invalid("年龄须为 15 岁以上的有效整数");
        throw ApiException.invalid("请为「" + key + "」填写 " + minimum + " 至 " + maximum + " 之间的整数");
    }

    private static void validateSkills(Ledger ledger, Ledger prior, boolean creating) {
        var keys = new HashSet<>(ledger.data.keySet());
        for (var field : List.of(ledger.bases, ledger.parts, ledger.interests)) field.fieldNames().forEachRemaining(keys::add);
        for (var group : ledger.choices) for (var value : group) keys.add(value.asText());
        var duplicates = new HashMap<String, Boolean>();
        for (String key : keys) {
            if (!CharacterChecks.isCocSkill(key) || key.equals(CREDIT)) continue;
            Integer total = ledger.total(key);
            var recording = ledger.recording(key);
            var oldRecording = prior.previousRecording(key);
            String specialty = ledger.specialty(key);
            boolean unchanged = !prior.data.isEmpty() && specialty.equals(prior.specialty(key))
                    && amount(recording.occupation()) <= amount(oldRecording.occupation())
                    && amount(recording.growth()) <= amount(oldRecording.growth()) && recording.interest() <= oldRecording.interest()
                    && (recording.base() == null || oldRecording.base() != null && recording.base() <= oldRecording.base())
                    && (!ledger.chosen(key) || prior.chosen(key));

            if (CocSkillRules.MODERN_SKILLS.containsKey(key) && CocSkillRules.isClassic(ledger.data.get("era"))
                    && (CocSkillRules.historicalModernSkill(key, total, recording) || ledger.chosen(key))
                    && !(unchanged && CocSkillRules.isClassic(prior.data.get("era")))) {
                throw ApiException.invalid("「" + CharacterChecks.cocSkillLabel(key) + "」不适用于当前时代");
            }
            if (key.equals(MYTHOS)) {
                if (amount(recording.occupation()) > 0 || recording.interest() > 0
                        || ledger.bases.has(key) && !ledger.bases.path(key).equals(prior.bases.path(key))) {
                    throw ApiException.invalid("克苏鲁神话不能分配职业点或兴趣点，也不能设置基础值");
                }
                if (creating && (amount(total) > 0 || amount(recording.growth()) > 0)) throw ApiException.invalid("新调查员的克苏鲁神话从 0 开始");
                if (amount(total) > 99 && !Objects.equals(total, prior.total(key))) throw ApiException.invalid("克苏鲁神话最高为 99%");
            }
            if (ledger.parts.has(key) && recording.occupation() == null || ledger.bases.has(key) && recording.base() == null) {
                throw ApiException.invalid("请填写有效的技能点数明细");
            }
            int computed = Objects.requireNonNullElseGet(recording.base(), () -> ledger.base(key)) + recording.allocated();
            String rawTotal = ledger.data.getOrDefault(key, "");
            boolean sameTotal = !prior.data.isEmpty() && (rawTotal.equals(prior.data.get(key)) || total != null && total.equals(prior.total(key)));
            if (!sameTotal && (total == null && (!rawTotal.isBlank() || recording.hasAllocation() || recording.base() != null)
                    || total != null && total != computed)) throw ApiException.invalid("「" + CharacterChecks.cocSkillLabel(key) + "」的全值与点数明细不符");
            if (recording.base() != null && !Objects.equals(recording.base(), oldRecording.base()) && !sameTotal) {
                throw ApiException.invalid("「" + CharacterChecks.cocSkillLabel(key) + "」的基础值由规则决定");
            }

            if (CharacterChecks.cocSkillNeedsSpecialty(key)) {
                if (specialty.isEmpty()) {
                    if (!unchanged && (recording.hasAllocation() || recording.base() != null || ledger.chosen(key))) throw ApiException.invalid("请填写技能专长名称");
                } else if (!CocSkillRules.isRifle(key, specialty)) validateSpecialty(duplicates, key, specialty, unchanged);
            }
        }
    }

    private static void validateRifles(Ledger ledger, Ledger prior) {
        var current = ledger.rifleRecords();
        var historical = prior.rifleRecords();
        if (historical.size() <= 1) {
            if (current.size() > 1) throw ApiException.invalid("技能专长「步枪 / 霰弹枪」重复");
            return;
        }
        if (!current.equals(historical)) throw ApiException.invalid("请保留原有的步枪 / 霰弹枪技能栏");
        if (!ledger.rifle.equals(prior.rifle)) throw ApiException.invalid("该分配会使旧重复记录成为当前步枪 / 霰弹枪技能，请调整点数");
        for (String key : historical) {
            if (!key.equals(prior.rifle) && !ledger.keepsRifleRecord(key, prior)) {
                throw ApiException.invalid("请保留旧的步枪 / 霰弹枪重复记录");
            }
        }
    }

    private static void validateSpecialty(Map<String, Boolean> duplicates, String key, String specialty, boolean unchanged) {
        String group = key.replaceFirst("_(?:two|three)$", "");
        String name = CocSkillRules.normalize(CocSkillRules.specialtyName(key, specialty));
        if (!unchanged && (group.equals("fighting_other") && Set.of("斗殴", "鬥毆", "brawl", "brawling").contains(name)
                || group.equals("firearms_other") && Set.of("手枪", "手槍", "handgun", "pistol").contains(name))) {
            throw ApiException.invalid("「" + specialty + "」已有固定技能栏");
        }
        Boolean previous = duplicates.putIfAbsent(group + ":" + name, unchanged);
        if (previous != null && (!previous || !unchanged)) throw ApiException.invalid("技能专长「" + specialty + "」重复");
    }

    private static int amount(Integer value) { return value == null ? 0 : value; }

    private static int customOccupation(Map<String, String> data) {
        return CocCustomSkills.read(data.get(CocCustomSkills.FIELD)).stream().mapToInt(CocCustomSkills.Skill::occupation).sum();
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
        return CocSkillRules.metadata(data.get(key));
    }

    private static int skillNumber(JsonNode node) {
        if (node.isMissingNode()) return 0;
        if (node.isIntegralNumber() && node.canConvertToInt() && node.intValue() >= 0 && node.intValue() <= 999) return node.intValue();
        throw ApiException.invalid("信用评级点数须为有效整数");
    }

    private static Credit credit(Ledger ledger, boolean historical) {
        Integer saved = ledger.total(CREDIT);
        if (saved == null && !historical && !ledger.data.getOrDefault(CREDIT, "").isBlank()) throw ApiException.invalid("信用评级须为有效整数");
        int total = amount(saved);
        var pair = ledger.parts.path(CREDIT);
        int personal = skillNumber(ledger.interests.path(CREDIT));
        int base = skillNumber(ledger.bases.path(CREDIT));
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
            int allocated = ledger.jobs(0).values().stream().mapToInt(Integer::intValue).sum();
            // Same classification as readCocSkillPoints for sheets predating explicit point splits.
            Long budget = CocOccupationRules.declaredBudget(ledger.data);
            if (budget != null && remaining + allocated <= budget) job = remaining;
            else growth = remaining;
        }
        return new Credit(total, job, personal, base, growth);
    }
}
