package chat.tabletop;

import static chat.tabletop.Permissions.MANAGE_SERVER;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@Service
class CharacterWorkshop {
    private static final Pattern NUMBER = Pattern.compile("[+-]?(?:[0-9]+(?:\\.[0-9]+)?|\\.[0-9]+)");
    private static final TypeReference<List<RuleField>> FIELDS_TYPE = new TypeReference<>() {};
    private static final String COPYABLE = """
            FROM character_rules r JOIN servers s ON s.id=r.server_id
            JOIN members m ON m.server_id=s.id AND m.user_id=?
            WHERE r.server_id<>? AND r.copy_allowed AND NOT s.disabled
            """;

    record RuleField(String label, String type) {}
    record RuleInput(String name, String description, List<RuleField> fields, boolean copyAllowed, int revision,
                     List<RuleChecks.Check> checks) {}
    record SheetInput(long ruleId, int revision, String name, List<String> values) {}
    record Workshop(List<Map<String, Object>> rules, List<Map<String, Object>> sheets,
                    List<Map<String, Object>> copySources, boolean canManage) {}

    private final Database db;
    private final Permissions permissions;
    private final ObjectMapper json;
    private final RuleChecks ruleChecks;

    CharacterWorkshop(Database db, Permissions permissions, ObjectMapper json, RuleChecks ruleChecks) {
        this.db = db;
        this.permissions = permissions;
        this.json = json;
        this.ruleChecks = ruleChecks;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Workshop list(long server, long actor) {
        boolean canManage = permissions.server(server, actor).grants().contains(MANAGE_SERVER);
        var rules = db.rows("""
                SELECT id,name,description,fields::text AS fields,copy_allowed,source_server_name,revision,
                       roll_checks::text AS checks
                FROM character_rules WHERE server_id=? ORDER BY id
                """, server);
        var sheets = db.rows("""
                SELECT id,name,rule_name,fields::text AS fields,field_values::text AS "values",revision
                FROM character_sheets WHERE server_id=? AND owner_id=? ORDER BY id
                """, server, actor);
        for (var rule : rules) {
            decode(rule, "fields");
            rule.put("checks", ruleChecks.read((String) rule.get("checks")));
        }
        for (var sheet : sheets) {
            decode(sheet, "fields");
            decode(sheet, "values");
        }
        var copySources = canManage ? db.rows("""
                SELECT r.id,r.name,r.description,s.name AS server_name
                """ + COPYABLE + " ORDER BY s.name,s.id,r.name,r.id", actor, server) : List.<Map<String, Object>>of();
        return new Workshop(rules, sheets, copySources, canManage);
    }

    @Transactional
    void saveRule(long server, long actor, Long rule, RuleInput input) {
        permissions.lockServer(server, actor).require(MANAGE_SERVER);
        String name = Input.required(input.name(), 80, "规则名称");
        String description = optionalText(input.description(), 4000);
        String fields = encode(validateFields(input.fields()));
        String checks = ruleChecks.write(input.checks());
        if (rule == null) {
            db.update("""
                    INSERT INTO character_rules(server_id,name,description,fields,copy_allowed,roll_checks)
                    VALUES (?,?,?,?::jsonb,?,COALESCE(?::jsonb,'[]'::jsonb))
                    """, server, name, description, fields, input.copyAllowed(), checks);
            return;
        }
        db.one("SELECT id FROM character_rules WHERE server_id=? AND id=?", server, rule);
        checkRevision(db.update("""
                UPDATE character_rules SET name=?,description=?,fields=?::jsonb,copy_allowed=?,
                       roll_checks=COALESCE(?::jsonb,roll_checks),revision=revision+1
                WHERE server_id=? AND id=? AND revision=?
                """, name, description, fields, input.copyAllowed(), checks, server, rule, input.revision()));
    }

    @Transactional
    void copyRule(long server, long actor, long sourceRule) {
        permissions.lockServer(server, actor).require(MANAGE_SERVER);
        int copied = db.update("""
                INSERT INTO character_rules(server_id,name,description,fields,source_server_name,roll_checks)
                SELECT ?,r.name,r.description,r.fields,s.name,r.roll_checks
                """ + COPYABLE + " AND r.id=?", server, actor, server, sourceRule);
        if (copied == 0) throw ApiException.missing();
    }

    @Transactional
    void createSheet(long server, long actor, SheetInput input) {
        permissions.lockServer(server, actor);
        var rule = db.one("""
                SELECT name,fields::text AS fields,revision FROM character_rules WHERE server_id=? AND id=?
                """, server, input.ruleId());
        if (!rule.get("revision").equals(input.revision())) {
            throw new ApiException(409, "规则已更新，请返回列表后重新选择");
        }
        String fields = (String) rule.get("fields");
        db.update("""
                INSERT INTO character_sheets(server_id,owner_id,rule_id,rule_name,name,fields,field_values)
                VALUES (?,?,?,?,?,?::jsonb,?::jsonb)
                """, server, actor, input.ruleId(), rule.get("name"), Input.required(input.name(), 80, "人物名称"),
                fields, validateValues(fields, input.values()));
    }

    @Transactional
    void updateSheet(long server, long actor, long sheet, SheetInput input) {
        permissions.lockServer(server, actor);
        var existing = db.one("""
                SELECT fields::text AS fields FROM character_sheets WHERE server_id=? AND owner_id=? AND id=?
                """, server, actor, sheet);
        String name = Input.required(input.name(), 80, "人物名称");
        String values = validateValues((String) existing.get("fields"), input.values());
        checkRevision(db.update("""
                UPDATE character_sheets SET name=?,field_values=?::jsonb,revision=revision+1
                WHERE server_id=? AND owner_id=? AND id=? AND revision=?
                """, name, values, server, actor, sheet, input.revision()));
    }

    private static void checkRevision(int changed) {
        if (changed == 0) throw new ApiException(409, "内容已更新，请返回列表后重新打开");
    }

    private static List<RuleField> validateFields(List<RuleField> fields) {
        if (fields == null || fields.size() > 24) {
            throw ApiException.invalid("规则最多包含 24 个人物卡字段");
        }
        var labels = new HashSet<String>();
        return fields.stream().map(field -> {
            if (field == null || (!"TEXT".equals(field.type()) && !"NUMBER".equals(field.type()))) {
                throw ApiException.invalid("请选择有效的字段类型");
            }
            String label = Input.required(field.label(), 40, "字段名称");
            if (!labels.add(label)) throw ApiException.invalid("字段名称不能重复");
            return new RuleField(label, field.type());
        }).toList();
    }

    String validateValues(String fields, List<String> values) {
        List<RuleField> definitions;
        try {
            definitions = json.readValue(fields, FIELDS_TYPE);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException(error);
        }
        if (values == null || values.size() != definitions.size() || values.stream().anyMatch(java.util.Objects::isNull)) {
            throw ApiException.invalid("人物卡字段与规则不匹配");
        }
        var cleaned = values.stream().map(value -> optionalText(value, 1000)).toList();
        for (int index = 0; index < definitions.size(); index++) {
            var field = definitions.get(index);
            var value = cleaned.get(index);
            if ("NUMBER".equals(field.type()) && !value.isEmpty()
                    && (value.length() > 30 || !NUMBER.matcher(value).matches())) {
                throw ApiException.invalid(field.label() + "须为数字，最多 30 个字符");
            }
        }
        return encode(cleaned);
    }

    private static String optionalText(String value, int limit) {
        if (value == null) return "";
        if (value.length() > limit || value.indexOf(0) >= 0) {
            throw ApiException.invalid("内容无效或超过 " + limit + " 个字符");
        }
        return value.strip();
    }

    private void decode(Map<String, Object> row, String key) {
        try {
            row.put(key, json.readTree((String) row.get(key)));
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
@RequestMapping("/api/servers/{server}/character-workshop")
class CharacterWorkshopController {
    record CopyInput(long sourceRuleId) {}
    private final CharacterWorkshop workshop;

    CharacterWorkshopController(CharacterWorkshop workshop) {
        this.workshop = workshop;
    }

    @GetMapping
    CharacterWorkshop.Workshop list(Accounts.Identity actor, @PathVariable long server) {
        return workshop.list(server, actor.id());
    }

    @PostMapping("/rules")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void createRule(Accounts.Identity actor, @PathVariable long server, @RequestBody CharacterWorkshop.RuleInput input) {
        workshop.saveRule(server, actor.id(), null, input);
    }

    @PutMapping("/rules/{rule}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void updateRule(Accounts.Identity actor, @PathVariable long server, @PathVariable long rule,
                    @RequestBody CharacterWorkshop.RuleInput input) {
        workshop.saveRule(server, actor.id(), rule, input);
    }

    @PostMapping("/rules/copy")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void copy(Accounts.Identity actor, @PathVariable long server, @RequestBody CopyInput input) {
        workshop.copyRule(server, actor.id(), input.sourceRuleId());
    }

    @PostMapping("/sheets")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void createSheet(Accounts.Identity actor, @PathVariable long server, @RequestBody CharacterWorkshop.SheetInput input) {
        workshop.createSheet(server, actor.id(), input);
    }

    @PutMapping("/sheets/{sheet}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void updateSheet(Accounts.Identity actor, @PathVariable long server, @PathVariable long sheet,
                     @RequestBody CharacterWorkshop.SheetInput input) {
        workshop.updateSheet(server, actor.id(), sheet, input);
    }
}
