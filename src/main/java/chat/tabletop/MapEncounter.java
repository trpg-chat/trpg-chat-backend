package chat.tabletop;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Token profiles and initiative for a map whose channel has already been locked by Tabletop. */
final class MapEncounter {
    private final Database db;

    MapEncounter(Database db) { this.db = db; }

    static String color(JsonNode value) {
        String color = value.asText();
        if (!Set.of("blue", "green", "amber", "red", "violet").contains(color)) {
            throw ApiException.invalid("请选择有效的标记颜色");
        }
        return color;
    }

    void updateProfile(long channel, long file, long id, JsonNode body) {
        String label = Input.required(body.path("label").textValue(), 40, "棋子名称");
        String color = color(body.path("color"));
        int size = integer(body.path("sizeCells"), 1, 6, "占格边长");
        Integer hp = optionalInteger(body.path("hp"), -99999, 99999, "当前生命值");
        Integer maxHp = optionalInteger(body.path("maxHp"), 1, 99999, "生命上限");
        if (hp != null && maxHp != null && hp > maxHp) throw ApiException.invalid("当前生命值不能超过生命上限");
        Integer initiative = optionalInteger(body.path("initiative"), -999, 999, "先攻");
        String status = body.path("statusText").textValue();
        if (status == null || status.length() > 80 || status.indexOf(0) >= 0) throw ApiException.invalid("状态最多 80 个字符");
        int version = integer(body.path("profileVersion"), 0, Integer.MAX_VALUE, "棋子版本");
        var current = db.one("SELECT profile_version,active_round FROM tabletop_map_tokens WHERE channel_id=? AND file_id=? AND id=?",
                channel, file, id);
        if ((int)current.get("profileVersion") != version) throw new ApiException(409, "棋子资料已更新，请载入最新资料后重试");
        if (initiative == null && current.get("activeRound") != null) leaveOrder(channel, file, id);
        db.update("""
                UPDATE tabletop_map_tokens SET label=?,color=?,size_cells=?,hp=?,max_hp=?,status_text=?,initiative=?,profile_version=profile_version+1
                WHERE channel_id=? AND file_id=? AND id=?
                """, label, color, size, hp, maxHp, status.strip(), initiative, channel, file, id);
    }

    private static Integer optionalInteger(JsonNode value, int min, int max, String field) {
        return value.isNull() ? null : integer(value, min, max, field);
    }

    private static int integer(JsonNode value, int min, int max, String field) {
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < min || value.intValue() > max) {
            throw ApiException.invalid(field + "须为 " + min + " 至 " + max + " 之间的整数");
        }
        return value.intValue();
    }

    record Turn(long id, int round) {}

    private record Order(List<Long> ids, Turn current) {}

    private Order order(long channel, long file) {
        var rows = db.rows("""
                SELECT id,active_round FROM tabletop_map_tokens
                WHERE channel_id=? AND file_id=? AND initiative IS NOT NULL ORDER BY initiative DESC,id
                """, channel, file);
        var active = rows.stream().filter(row -> row.get("activeRound") != null)
                .map(row -> new Turn((long)row.get("id"), (int)row.get("activeRound"))).findFirst().orElse(null);
        return new Order(rows.stream().map(row -> (long)row.get("id")).toList(), active);
    }

    void changeTurn(long channel, long file, JsonNode body) {
        var order = order(channel, file);
        Turn current = order.current();
        if (!Objects.equals(current, expectedTurn(body))) {
            throw new ApiException(409, "行动顺序已更新，请查看当前回合");
        }
        Turn next = switch (body.path("action").asText()) {
            case "start" -> {
                if (current != null || order.ids().isEmpty()) throw ApiException.invalid("请先为参战棋子填写先攻");
                yield new Turn(order.ids().getFirst(), 1);
            }
            case "advance" -> {
                if (current == null) throw ApiException.invalid("请先开始遭遇");
                yield successor(order.ids(), current);
            }
            case "end" -> null;
            default -> throw ApiException.invalid("请选择有效的回合操作");
        };
        setTurn(channel, file, current, next);
    }

    private static Turn expectedTurn(JsonNode body) {
        var id = body.path("tokenId");
        var round = body.path("round");
        if (id.isNull() && round.isNull()) return null;
        if (!id.isIntegralNumber() || !id.canConvertToLong() || id.longValue() <= 0) throw ApiException.invalid("行动棋子无效");
        return new Turn(id.longValue(), integer(round, 1, Integer.MAX_VALUE, "轮次"));
    }

    void leaveOrder(long channel, long file, long id) {
        var order = order(channel, file);
        var current = order.current();
        if (current != null && current.id() == id) {
            setTurn(channel, file, current, order.ids().size() == 1 ? null : successor(order.ids(), current));
        }
    }

    static Turn successor(List<Long> order, Turn current) {
        int index = order.indexOf(current.id()) + 1;
        return index == order.size() ? new Turn(order.getFirst(), Math.incrementExact(current.round()))
                : new Turn(order.get(index), current.round());
    }

    private void setTurn(long channel, long file, Turn current, Turn next) {
        if (Objects.equals(current, next)) return;
        if (current != null) db.update("UPDATE tabletop_map_tokens SET active_round=NULL WHERE channel_id=? AND file_id=? AND id=?",
                channel, file, current.id());
        if (next != null) db.update("UPDATE tabletop_map_tokens SET active_round=? WHERE channel_id=? AND file_id=? AND id=?",
                next.round(), channel, file, next.id());
    }
}
