package chat.tabletop;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@Service
class RuleChecks {
    private static final Pattern KEY = Pattern.compile("[a-z][a-z0-9_-]{0,23}");
    private static final TypeReference<List<Check>> CHECKS = new TypeReference<>() {};
    private static final int SCORE_LIMIT = 1_000_000_000;
    private static final int MODIFIER_LIMIT = 1_000_000;

    enum Comparison { NONE, GTE, LTE, BANDS }

    record Band(Integer minimum, String label) {}
    record Check(String key, String label, String formula, Comparison comparison, List<Band> bands) {}

    private final Database db;
    private final Permissions permissions;
    private final ObjectMapper json;

    RuleChecks(Database db, Permissions permissions, ObjectMapper json) {
        this.db = db;
        this.permissions = permissions;
        this.json = json;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    List<Map<String, Object>> list(long server, long actor) {
        permissions.server(server, actor);
        var rules = db.rows("""
                SELECT id,name,revision,roll_checks::text AS checks FROM character_rules
                WHERE server_id=? AND roll_checks <> '[]'::jsonb ORDER BY name,id
                """, server);
        for (var rule : rules) rule.put("checks", read((String) rule.get("checks")));
        return rules;
    }

    RuleDice roll(long server, String expression) {
        var parts = expression.split("\\s+");
        if (parts.length < 4 || parts.length > 6 || !KEY.matcher(parts[2]).matches()) {
            throw usage();
        }
        long ruleId;
        try {
            ruleId = Long.parseLong(parts[1]);
        } catch (NumberFormatException error) {
            throw usage();
        }
        if (ruleId <= 0) throw usage();

        var rule = db.one("""
                SELECT name,revision,roll_checks::text AS checks FROM character_rules WHERE server_id=? AND id=?
                """, server, ruleId);
        if (parts.length == 6 && integer(parts[5], Integer.MAX_VALUE) != (int) rule.get("revision")) {
            throw new ApiException(409, "规则已更新，请重新选择检定");
        }
        var check = read((String) rule.get("checks")).stream().filter(item -> item.key().equals(parts[2])).findFirst()
                .orElseThrow(() -> ApiException.invalid("规则中找不到这项检定"));
        boolean needsTarget = check.comparison() == Comparison.GTE || check.comparison() == Comparison.LTE;
        if (needsTarget == "-".equals(parts[3])) {
            throw ApiException.invalid(needsTarget ? "这项检定需要填写目标值" : "这项检定请用 - 代替目标值");
        }
        int target = needsTarget ? integer(parts[3], SCORE_LIMIT) : 0;
        int modifier = parts.length >= 5 ? integer(parts[4], MODIFIER_LIMIT) : 0;
        var result = DiceExpression.roll(check.formula(), modifier);
        String outcome = switch (check.comparison()) {
            case NONE -> "合计";
            case GTE -> (result.total() >= target ? "成功" : "失败") + " · 目标 ≥ " + target;
            case LTE -> (result.total() <= target ? "成功" : "失败") + " · 目标 ≤ " + target;
            case BANDS -> outcomeBand(check.bands(), result.total());
        };
        String formula = check.formula().replace("modifier", "(" + modifier + ")");
        return new RuleDice(formula, result.rolls(), result.total(), (String) rule.get("name"), check.label(), outcome);
    }

    String write(List<Check> checks) {
        if (checks == null) return null;
        if (checks.size() > 16) throw ApiException.invalid("每套规则最多包含 16 项检定");
        var keys = new HashSet<String>();
        var checked = new ArrayList<Check>(checks.size());
        for (var item : checks) {
            if (item == null || item.key() == null || !KEY.matcher(item.key()).matches()) {
                throw ApiException.invalid("检定指令须以小写字母开头，最多 24 个小写字母、数字、连字符或下划线");
            }
            if (!keys.add(item.key())) throw ApiException.invalid("检定指令不能重复");
            if (item.comparison() == null) throw ApiException.invalid("请选择检定的结算方式");
            String label = Input.required(item.label(), 40, "检定名称");
            String formula = Input.required(item.formula(), 180, "检定算式");
            DiceExpression.validate(formula);
            var bands = item.comparison() == Comparison.BANDS ? validateBands(item.bands()) : List.<Band>of();
            checked.add(new Check(item.key(), label, formula, item.comparison(), bands));
        }
        try {
            return json.writeValueAsString(checked);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException(error);
        }
    }

    List<Check> read(String checks) {
        try {
            return json.readValue(checks, CHECKS);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException(error);
        }
    }

    private static List<Band> validateBands(List<Band> bands) {
        if (bands == null || bands.isEmpty() || bands.size() > 8) {
            throw ApiException.invalid("分档检定须包含 1–8 个结果档");
        }
        var minimums = new HashSet<Integer>();
        var checked = new ArrayList<Band>(bands.size());
        for (var band : bands) {
            if (band == null || band.minimum() == null || band.minimum() < -SCORE_LIMIT || band.minimum() > SCORE_LIMIT) {
                throw ApiException.invalid("结果档门槛须为绝对值不超过 10 亿的整数");
            }
            if (!minimums.add(band.minimum())) throw ApiException.invalid("结果档门槛不能重复");
            checked.add(new Band(band.minimum(), Input.required(band.label(), 40, "结果档名称")));
        }
        checked.sort(Comparator.comparingInt(Band::minimum).reversed());
        return checked;
    }

    private static String outcomeBand(List<Band> bands, int total) {
        return bands.stream().filter(band -> total >= band.minimum()).findFirst()
                .map(band -> band.label() + " · 门槛 ≥ " + band.minimum()).orElse("未达到最低结果档");
    }

    private static int integer(String text, int limit) {
        try {
            int value = Integer.parseInt(text);
            if (value >= -limit && value <= limit) return value;
        } catch (NumberFormatException ignored) {
            // Return the same validation message for malformed or out-of-range values.
        }
        throw ApiException.invalid("目标值或修正值须为范围内的整数");
    }

    private static ApiException usage() {
        return ApiException.invalid("自定义掷骰格式如 /roll rule 3 attack 15 2，无目标时填写 -");
    }
}

@RestController
class RuleChecksController {
    private final RuleChecks checks;

    RuleChecksController(RuleChecks checks) {
        this.checks = checks;
    }

    @GetMapping("/api/servers/{server}/dice-checks")
    List<Map<String, Object>> list(Accounts.Identity actor, @PathVariable long server) {
        return checks.list(server, actor.id());
    }
}
