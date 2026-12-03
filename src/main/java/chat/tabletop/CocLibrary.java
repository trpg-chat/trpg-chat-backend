package chat.tabletop;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Service
class CocLibrary {
    record InputEntry(String kind, JsonNode data, Integer revision) {}
    record Entry(long id, String kind, ObjectNode data, int revision) {}

    private static final String COLUMNS = "id,kind,data::text AS data,revision";
    private static final String ROLL_PARAMETERS = "roll_parameters";
    private static final Map<String, Set<String>> FIELDS = Map.of(
            "ITEM", Set.of("name", "condition", "location", "slots", "notes", "source", ROLL_PARAMETERS),
            "WEAPON", Set.of("name", "type", "skill", "chance", "damage", "range", "impale",
                    "attacks", "capacity", "initial_ammo", "malfunction", "notes", "source", ROLL_PARAMETERS),
            "SPELL", Set.of("name", "other_cost", "mp_cost", "san_cost", "casting_time", "effect", "source", ROLL_PARAMETERS));
    private static final Set<String> PARAMETER_KEYS = Set.of("slots", "chance", "damage", "range", "impale", "attacks",
            "capacity", "initial_ammo", "malfunction", "other_cost", "mp_cost", "san_cost", "casting_time");
    private static final Set<String> MULTIPLE_VALUES = Set.of("damage", "range", "attacks", "capacity", "other_cost",
            "mp_cost", "san_cost", "casting_time");
    private static final Set<String> DICE_COSTS = Set.of("other_cost", "mp_cost", "san_cost", "casting_time");
    private static final Set<String> WIDE_VALUES = Set.of("range", "capacity", "initial_ammo", "casting_time");
    private final Database db;
    private final ObjectMapper json;

    CocLibrary(Database db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    @Transactional(readOnly = true)
    List<Entry> list(long owner) {
        return db.rows("SELECT " + COLUMNS + " FROM coc_library_entries WHERE owner_id=? ORDER BY id", owner)
                .stream().map(this::decode).toList();
    }

    @Transactional(readOnly = true)
    Entry get(long owner, long id) {
        return decode(db.one("SELECT " + COLUMNS + " FROM coc_library_entries WHERE owner_id=? AND id=?", owner, id));
    }

    @Transactional
    Entry create(long owner, InputEntry input) {
        String data = validatedData(input);
        return decode(db.one("INSERT INTO coc_library_entries(owner_id,kind,data) VALUES (?,?,?::jsonb) RETURNING "
                + COLUMNS, owner, input.kind(), data));
    }

    @Transactional
    Entry update(long owner, long id, InputEntry input) {
        var existing = lock(owner, id, input.revision());
        if (!existing.get("kind").equals(input.kind())) throw ApiException.invalid("不能更改资料类型");
        String data = validatedData(input);
        return decode(db.one("UPDATE coc_library_entries SET data=?::jsonb,revision=revision+1 WHERE owner_id=? AND id=? RETURNING "
                + COLUMNS, data, owner, id));
    }

    @Transactional
    void delete(long owner, long id, int revision) {
        lock(owner, id, revision);
        db.update("DELETE FROM coc_library_entries WHERE owner_id=? AND id=?", owner, id);
    }

    private Map<String, Object> lock(long owner, long id, Integer revision) {
        var row = db.one("SELECT revision,kind FROM coc_library_entries WHERE owner_id=? AND id=? FOR UPDATE", owner, id);
        if (revision == null || revision < 1) throw ApiException.invalid("请提供资料版本");
        if (!revision.equals(row.get("revision"))) throw new ApiException(409, "资料已更新，请刷新后重试");
        return row;
    }

    String validatedData(InputEntry input) {
        var fields = input.kind() == null ? null : FIELDS.get(input.kind());
        if (fields == null) throw ApiException.invalid("请选择物品、武器或法术");
        var data = input.data();
        if (data == null || !data.isObject()) throw ApiException.invalid("资料内容须为对象");
        var result = json.createObjectNode();
        for (var field : data.properties()) {
            String key = field.getKey();
            if (!fields.contains(key) || !field.getValue().isTextual()) throw ApiException.invalid("资料字段或内容类型无效");
            String text = field.getValue().textValue();
            int limit = key.equals(ROLL_PARAMETERS) ? 3200 : key.equals("notes") || key.equals("effect") ? 4000 : 1000;
            if (text.length() > limit || text.indexOf(0) >= 0) throw ApiException.invalid("资料字段内容无效或超出长度限制");
            if (key.equals(ROLL_PARAMETERS) && !text.isEmpty()) validateRollParameters(fields, text);
            if (!text.isEmpty()) result.put(key, text);
        }
        result.put("name", Input.required(result.path("name").textValue(), 1000, "资料名称"));
        // Each card stores up to 4000 characters per record array, including a fresh UUID for each copy.
        var copy = result.deepCopy().put("id", "00000000-0000-0000-0000-000000000000");
        if (json.createArrayNode().add(copy).toString().length() > 4000) throw ApiException.invalid("资料内容超过卡面单组的保存容量");
        return result.toString();
    }

    private void validateRollParameters(Set<String> allowedFields, String text) {
        try {
            JsonNode payload = json.readTree(text);
            var parameters = payload.path("fields");
            if (!payload.isObject() || !payload.path("version").isIntegralNumber() || payload.path("version").asInt() != 1
                    || !parameters.isObject() || parameters.isEmpty())
                throw ApiException.invalid("检定参数格式无效");
            for (var field : parameters.properties()) {
                String key = field.getKey();
                if (!allowedFields.contains(key) || !PARAMETER_KEYS.contains(key)
                        || !field.getValue().isArray() || field.getValue().isEmpty()
                        || field.getValue().size() > (MULTIPLE_VALUES.contains(key) ? 4 : 1))
                    throw ApiException.invalid("检定参数字段无效");
                for (JsonNode value : field.getValue()) {
                    if (!value.isObject() || !validParameterValue(key, value))
                        throw ApiException.invalid("检定参数数值无效");
                }
            }
        } catch (JsonProcessingException error) {
            throw ApiException.invalid("检定参数格式无效");
        }
    }

    private static boolean validParameterValue(String field, JsonNode value) {
        if (value.has("unit") && (!value.path("unit").isTextual() || value.path("unit").asText().length() > 20))
            return false;
        return switch (value.path("mode").asText()) {
            case "fixed" -> switch (field) {
                case "damage" -> integerBetween(value.path("value"), -999, 999);
                case "impale" -> integerBetween(value.path("value"), 0, 1);
                case "malfunction" -> integerBetween(value.path("value"), 1, 100);
                default -> integerBetween(value.path("value"), 0, WIDE_VALUES.contains(field) ? 99999 : 999);
            };
            case "attribute" -> ("chance".equals(field) || "range".equals(field) || DICE_COSTS.contains(field))
                    && validAttributeTerms(value.path("terms"));
            case "skill" -> "chance".equals(field) && value.path("skill").isTextual()
                    && value.path("skill").asText().matches("[a-z_][^\\x00-\\x1f\\x7f]{0,159}");
            case "dice" -> {
                boolean damage = "damage".equals(field);
                if (!damage && !DICE_COSTS.contains(field)) yield false;
                var dice = value.path("dice");
                var db = value.path("db");
                if (!dice.isArray() || dice.size() > 4 || !integerBetween(value.path("modifier"), damage ? -999 : 0,
                        WIDE_VALUES.contains(field) ? 99999 : 999)
                        || (!db.isMissingNode() && (!damage || !db.isNumber() || (db.asDouble() != 0.5 && db.asDouble() != 1)))) yield false;
                boolean ok = !dice.isEmpty() || db.isNumber();
                for (JsonNode die : dice) ok &= integerBetween(die.path("count"), 1, 100) && integerBetween(die.path("sides"), 2, 1000);
                yield ok;
            }
            default -> false;
        };
    }

    private static boolean validAttributeTerms(JsonNode terms) {
        if (!terms.isArray() || terms.isEmpty() || terms.size() > 4) return false;
        for (JsonNode term : terms) {
            if (!Set.of("str", "con", "siz", "dex", "app", "int", "pow", "edu").contains(term.path("attribute").asText())
                    || !integerBetween(term.path("factor"), 1, 99) || !integerBetween(term.path("divisor"), 1, 99)) return false;
        }
        return true;
    }

    private static boolean integerBetween(JsonNode value, int min, int max) {
        return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= min && value.intValue() <= max;
    }

    Entry decode(Map<String, Object> row) {
        try {
            return new Entry((long) row.get("id"), (String) row.get("kind"),
                    json.readValue((String) row.get("data"), ObjectNode.class), (int) row.get("revision"));
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Invalid stored CoC library entry", error);
        }
    }

    static Set<String> cardEntryFields(String kind) { return FIELDS.get(kind); }
}

@RestController
@RequestMapping("/api/coc-library")
class CocLibraryController {
    private final CocLibrary library;

    CocLibraryController(CocLibrary library) {
        this.library = library;
    }

    @GetMapping
    List<CocLibrary.Entry> list(Accounts.Identity actor) {
        return library.list(actor.id());
    }

    @GetMapping("/{id}")
    CocLibrary.Entry get(Accounts.Identity actor, @PathVariable long id) {
        return library.get(actor.id(), id);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    CocLibrary.Entry create(Accounts.Identity actor, @RequestBody CocLibrary.InputEntry input) {
        return library.create(actor.id(), input);
    }

    @PutMapping("/{id}")
    CocLibrary.Entry update(Accounts.Identity actor, @PathVariable long id, @RequestBody CocLibrary.InputEntry input) {
        return library.update(actor.id(), id, input);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(Accounts.Identity actor, @PathVariable long id, @RequestParam int revision) {
        library.delete(actor.id(), id, revision);
    }
}
