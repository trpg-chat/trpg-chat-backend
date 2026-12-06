package chat.tabletop;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Service
class PersonalCharacters {
    private static final Set<String> BUILT_INS = Set.of("COC7", "DND2024");
    private static final Pattern FIELD_KEY = Pattern.compile("[A-Za-z][A-Za-z0-9_.-]{0,63}");
    private static final String JPEG_PREFIX = "data:image/jpeg;base64,";
    private static final String COLUMNS = """
            id,name,system_key AS system,revision,sheet_data::text AS data,share_token::text AS share_token,
            fields::text AS fields,field_values::text AS "values",rule_name,legacy_play_state::text AS legacy_play_state
            """;

    record SheetInput(String name, String system, Integer revision, JsonNode data, List<String> values, Boolean standardCreation) {
        SheetInput(String name, String system, Integer revision, JsonNode data, List<String> values) {
            this(name, system, revision, data, values, null);
        }
    }
    record ShareInput(Boolean enabled) {}
    record ShareStatus(String token) {}
    record ShareLookup(UUID token) {}
    record SharedCard(String name, JsonNode data) {}

    private final Database db;
    private final ObjectMapper json;

    PersonalCharacters(Database db, ObjectMapper json) {
        this.db = db;
        this.json = json;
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
        String data = encodeSheet(owner, input, null);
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
        if ("CUSTOM".equals(system)) throw ApiException.invalid("历史自定义人物卡仅供查看");
        rejectValues(input.values());
        if (input.data() == null) throw ApiException.invalid("请提供人物卡内容");
        String data = encodeSheet(owner, input, (String) existing.get("data"));
        int changed = db.update("""
                UPDATE character_sheets SET name=?,sheet_data=?::jsonb,revision=revision+1
                WHERE owner_id=? AND id=? AND revision=?
                """, name, data, owner, id, input.revision());
        if (changed == 0) throw new ApiException(409, "人物卡已更新，请重新打开后再保存");
        return decode(db.one("SELECT " + COLUMNS + " FROM character_sheets WHERE owner_id=? AND id=?", owner, id));
    }

    @Transactional
    ShareStatus share(long owner, long id, boolean enabled) {
        var row = db.one("""
                UPDATE character_sheets
                SET share_token=CASE WHEN ? THEN COALESCE(share_token,?) ELSE NULL END
                WHERE owner_id=? AND id=? AND system_key='COC7'
                RETURNING share_token::text AS token
                """, enabled, UUID.randomUUID(), owner, id);
        return new ShareStatus((String) row.get("token"));
    }

    @Transactional(readOnly = true)
    SharedCard shared(UUID token) {
        if (token == null) throw ApiException.missing();
        var row = db.one("""
                SELECT name,sheet_data::text AS data FROM character_sheets
                WHERE share_token=? AND system_key='COC7'
                """, token);
        return new SharedCard((String) row.get("name"), sheetData((String) row.get("data"), "COC7"));
    }

    static Map<String, String> validateData(JsonNode data) {
        return validateData(data, false);
    }

    static Map<String, String> validateData(JsonNode data, boolean cocPortrait) {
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
            if (cocPortrait && "portrait".equals(key)) {
                if (!text.isEmpty()) {
                    validatePortrait(text);
                    result.put(key, text);
                }
                continue;
            }
            total += key.length() + text.length();
            if (text.length() > 4000 || text.indexOf(0) >= 0 || total > 32768) {
                throw ApiException.invalid("人物卡字段最多 4000 个字符，总内容最多 32768 个字符");
            }
            result.put(key, text);
        }
        return result;
    }

    private static void validatePortrait(String portrait) {
        if (portrait.length() <= 60000 && portrait.startsWith(JPEG_PREFIX)) {
            try {
                byte[] bytes = Base64.getDecoder().decode(portrait.substring(JPEG_PREFIX.length()));
                if (bytes.length >= 4 && bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xd8
                        && bytes[bytes.length - 2] == (byte) 0xff && bytes[bytes.length - 1] == (byte) 0xd9) return;
            } catch (IllegalArgumentException invalidBase64) {
                // Fall through to the portrait validation error.
            }
        }
        throw ApiException.invalid("调查员画像须为有效的 JPEG，且编码后最多 60000 个字符");
    }

    private static void rejectValues(List<String> values) {
        if (values != null && !values.isEmpty()) throw ApiException.invalid("请使用人物卡内容字段");
    }

    private Map<String, Object> decode(Map<String, Object> row) {
        try {
            row.put("data", sheetData((String) row.get("data"), (String) row.get("system")));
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

    private JsonNode sheetData(String source, String system) {
        try {
            var data = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(source);
            data.remove(CampaignPlaySessions.runtimeKeys(system));
            return data;
        } catch (JsonProcessingException error) {
            throw new IllegalStateException(error);
        }
    }

    private String encodeSheet(long owner, SheetInput input, String previousJson) {
        String system = input.system();
        var data = validateData(input.data(), "COC7".equals(system));
        CampaignPlaySessions.runtimeKeys(system).forEach(data::remove);
        if ("COC7".equals(system)) {
            var previousSheet = previousJson == null ? null : sheetData(previousJson, system);
            CocCardPackUsage.validate(db, json, owner, data, previousSheet);
            if (Boolean.TRUE.equals(input.standardCreation())) {
                var previous = new LinkedHashMap<String, String>();
                if (previousSheet != null) previousSheet.properties().forEach(field ->
                        previous.put(field.getKey(), field.getValue().asText()));
                CocCreationRules.validate(data, previous, previousJson == null);
            } else CocCustomSkills.validate(data);
        }
        return encode(data);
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

    @PutMapping("/{id}/share")
    PersonalCharacters.ShareStatus share(Accounts.Identity actor, @PathVariable long id,
                                         @RequestBody PersonalCharacters.ShareInput input) {
        if (input.enabled() == null) throw ApiException.invalid("请选择开启或关闭分享");
        return characters.share(actor.id(), id, input.enabled());
    }

    @PostMapping("/shared/read")
    PersonalCharacters.SharedCard shared(@RequestBody PersonalCharacters.ShareLookup lookup) {
        return characters.shared(lookup.token());
    }
}
