package chat.tabletop;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@Service
class PersonalCharacters {
    private static final Set<String> BUILT_INS = Set.of("COC7", "DND2024");
    private static final Pattern FIELD_KEY = Pattern.compile("[A-Za-z][A-Za-z0-9_.-]{0,63}");
    private static final String COLUMNS = """
            id,name,system_key AS system,revision,sheet_data::text AS data,
            fields::text AS fields,field_values::text AS "values",rule_name,legacy_play_state::text AS legacy_play_state
            """;

    record SheetInput(String name, String system, Integer revision, JsonNode data, List<String> values) {}

    private final Database db;
    private final ObjectMapper json;
    private final CharacterWorkshop workshop;

    PersonalCharacters(Database db, ObjectMapper json, CharacterWorkshop workshop) {
        this.db = db;
        this.json = json;
        this.workshop = workshop;
    }

    @Transactional(readOnly = true)
    List<Map<String, Object>> list(long owner) {
        return db.rows("SELECT " + COLUMNS + " FROM character_sheets WHERE owner_id=? ORDER BY id", owner)
                .stream().map(this::decode).toList();
    }

    @Transactional
    Map<String, Object> create(long owner, SheetInput input) {
        String name = Input.required(input.name(), 80, "人物名称");
        if (input.system() == null || !BUILT_INS.contains(input.system())) {
            throw ApiException.invalid("请选择 COC7 或 DND2024 人物卡");
        }
        rejectValues(input.values());
        String data = encode(validateData(input.data()));
        return decode(db.one("""
                INSERT INTO character_sheets(owner_id,name,system_key,sheet_data,rule_name,fields,field_values)
                VALUES (?,?,?,?::jsonb,'','[]'::jsonb,'[]'::jsonb) RETURNING
                """ + COLUMNS, owner, name, input.system(), data));
    }

    @Transactional
    Map<String, Object> update(long owner, long id, SheetInput input) {
        // Ownership is checked before revision or card contents are disclosed.
        var existing = db.one("SELECT " + COLUMNS + " FROM character_sheets WHERE owner_id=? AND id=?", owner, id);
        String system = (String) existing.get("system");
        if (!system.equals(input.system())) throw ApiException.invalid("人物卡规则不能更改");
        if (input.revision() == null || input.revision() < 1) {
            throw ApiException.invalid("请提供有效的人物卡版本");
        }
        String name = Input.required(input.name(), 80, "人物名称");
        int changed;
        if ("CUSTOM".equals(system)) {
            if (input.data() != null && !validateData(input.data()).isEmpty()) {
                throw ApiException.invalid("自定义人物卡须使用原有字段");
            }
            String values = workshop.validateValues((String) existing.get("fields"), input.values());
            changed = db.update("""
                    UPDATE character_sheets SET name=?,field_values=?::jsonb,revision=revision+1
                    WHERE owner_id=? AND id=? AND revision=?
                    """, name, values, owner, id, input.revision());
        } else {
            rejectValues(input.values());
            if (input.data() == null) throw ApiException.invalid("请提供人物卡内容");
            String data = encode(validateData(input.data()));
            changed = db.update("""
                    UPDATE character_sheets SET name=?,sheet_data=?::jsonb,revision=revision+1
                    WHERE owner_id=? AND id=? AND revision=?
                    """, name, data, owner, id, input.revision());
        }
        if (changed == 0) throw new ApiException(409, "人物卡已更新，请重新打开后再保存");
        return decode(db.one("SELECT " + COLUMNS + " FROM character_sheets WHERE owner_id=? AND id=?", owner, id));
    }

    static Map<String, String> validateData(JsonNode data) {
        var result = new LinkedHashMap<String, String>();
        if (data == null) return result;
        if (!data.isObject() || data.size() > 256) {
            throw ApiException.invalid("人物卡须为最多 256 个字段的对象");
        }
        int total = 0;
        for (var field : data.properties()) {
            String key = field.getKey();
            JsonNode value = field.getValue();
            if (!FIELD_KEY.matcher(key).matches() || !value.isTextual()) {
                throw ApiException.invalid("人物卡字段名称或内容类型无效");
            }
            String text = value.textValue();
            total += key.length() + text.length();
            if (text.length() > 4000 || text.indexOf(0) >= 0 || total > 32768) {
                throw ApiException.invalid("人物卡字段最多 4000 个字符，总内容最多 32768 个字符");
            }
            result.put(key, text);
        }
        return result;
    }

    private static void rejectValues(List<String> values) {
        if (values != null && !values.isEmpty()) throw ApiException.invalid("请使用人物卡内容字段");
    }

    private Map<String, Object> decode(Map<String, Object> row) {
        try {
            row.put("data", json.readTree((String) row.get("data")));
            var data = (com.fasterxml.jackson.databind.node.ObjectNode) row.get("data");
            for (String key : CampaignPlaySessions.runtimeKeys((String) row.get("system"))) data.remove(key);
            Object legacy = row.remove("legacyPlayState");
            if (legacy instanceof String text) {
                var state = json.readTree(text);
                if (!state.isEmpty()) row.put("legacyPlayState", state);
            }
            if ("CUSTOM".equals(row.get("system"))) {
                row.put("fields", json.readTree((String) row.get("fields")));
                row.put("values", json.readTree((String) row.get("values")));
            } else {
                row.remove("fields");
                row.remove("values");
                row.remove("ruleName");
            }
            return row;
        } catch (JsonProcessingException error) {
            throw new IllegalStateException(error);
        }
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException(error);
        }
    }
}

@RestController
@RequestMapping("/api/characters")
class PersonalCharactersController {
    private final PersonalCharacters characters;

    PersonalCharactersController(PersonalCharacters characters) {
        this.characters = characters;
    }

    @GetMapping
    List<Map<String, Object>> list(Accounts.Identity actor) {
        return characters.list(actor.id());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> create(Accounts.Identity actor, @RequestBody PersonalCharacters.SheetInput input) {
        return characters.create(actor.id(), input);
    }

    @PutMapping("/{id}")
    Map<String, Object> update(Accounts.Identity actor, @PathVariable long id,
                               @RequestBody PersonalCharacters.SheetInput input) {
        return characters.update(actor.id(), id, input);
    }
}
