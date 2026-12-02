package chat.tabletop;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

final class CocCardPackUsage {
    private static final String MODE = "pack_usage";
    private static final String DIRECT = "DIRECT";
    private static final String BORROWED = "BORROWED";
    private static final Set<String> ORIGIN = Set.of(MODE, "pack_id", "pack_name", "pack_entry_id", "pack_entry_name",
            "pack_entry_revision");
    private static final Map<String, String> RECORDS = Map.of("coc_item_records", "ITEM", "coc_combat_records", "WEAPON",
            "coc_spell_records", "SPELL");

    static void validate(Database db, ObjectMapper json, long owner, Map<String, String> data, JsonNode previous) {
        for (var collection : RECORDS.entrySet()) {
            String field = collection.getKey();
            JsonNode pending = array(json, data.get(field));
            if (pending == null) continue;
            var existing = new HashMap<String, JsonNode>();
            JsonNode prior = array(json, previous == null ? null : previous.path(field).asText(null));
            if (prior != null) for (JsonNode record : prior) {
                if (hasOrigin(record)) existing.put(text(record, "id"), record);
            }
            var seen = new HashSet<String>();
            var duplicate = new HashSet<String>();
            for (JsonNode record : pending) {
                String id = text(record, "id");
                if (!seen.add(id)) duplicate.add(id);
                if (!hasOrigin(record) && !existing.containsKey(id)) continue;
                if (id.isBlank() || id.length() > 100 || duplicate.contains(id))
                    throw ApiException.invalid("扩展包条目的记录标识无效");
                validateRecord(db, json, owner, collection.getValue(), record, existing.get(id));
            }
            if (!duplicate.isEmpty()) for (JsonNode record : pending) {
                if (hasOrigin(record) && duplicate.contains(text(record, "id")))
                    throw ApiException.invalid("扩展包条目的记录标识重复");
            }
        }
    }

    private static void validateRecord(Database db, ObjectMapper json, long owner, String kind, JsonNode record, JsonNode previous) {
        String mode = text(record, MODE);
        if (!DIRECT.equals(mode) && !BORROWED.equals(mode)) throw ApiException.invalid("请保留扩展包条目的使用方式");
        if (!record.isObject() || java.util.stream.StreamSupport.stream(record.spliterator(), false).anyMatch(value -> !value.isTextual()))
            throw ApiException.invalid("扩展包条目须为文本字段");
        if (previous != null) {
            if (ORIGIN.stream().anyMatch(key -> !record.path(key).equals(previous.path(key))))
                throw ApiException.invalid("扩展包条目的使用方式与出处只能通过重新选用更改");
            if (DIRECT.equals(mode) && !record.equals(previous)) throw locked();
            return;
        }
        long pack = positive(record, "pack_id");
        long entry = positive(record, "pack_entry_id");
        long revision = positive(record, "pack_entry_revision");
        Map<String, Object> saved;
        try {
            saved = CocExpansionPacks.accessibleEntry(db, owner, pack, entry);
        } catch (ApiException error) {
            throw new ApiException(409, "扩展包条目已不可用，请重新选择");
        }
        if (!kind.equals(saved.get("kind")) || revision != (int) saved.get("revision"))
            throw new ApiException(409, "扩展包条目已更新，请重新选择");
        JsonNode original = read(json, (String) saved.get("data"));
        if (original == null || !original.isObject()) throw new IllegalStateException("Invalid stored CoC pack entry");
        if (!text(record, "pack_name").equals(saved.get("packName"))
                || !text(record, "pack_entry_name").equals(text(original, "name")))
            throw new ApiException(409, "扩展包名称或条目已更新，请重新选择");
        if (DIRECT.equals(mode)) {
            var fields = CocLibrary.cardEntryFields(kind);
            for (var value : record.properties()) {
                String key = value.getKey();
                if (!key.equals("id") && !ORIGIN.contains(key)
                        && (!fields.contains(key) || !value.getValue().equals(original.path(key)))) throw locked();
            }
            for (String key : fields) {
                if (!text(original, key).isEmpty() && !original.path(key).equals(record.path(key))) throw locked();
            }
        }
    }

    private static ApiException locked() { return ApiException.invalid("直接使用的扩展包条目不可编辑"); }

    private static boolean hasOrigin(JsonNode record) {
        return ORIGIN.stream().anyMatch(record::has);
    }

    private static long positive(JsonNode record, String key) {
        try {
            long value = Long.parseLong(text(record, key));
            if (value > 0) return value;
        } catch (NumberFormatException ignored) {
            // Unusable identifiers are rejected before the database lookup.
        }
        throw ApiException.invalid("扩展包条目标识无效");
    }

    private static String text(JsonNode node, String key) { return node.path(key).asText(""); }

    private static JsonNode array(ObjectMapper json, String source) {
        JsonNode value = read(json, source);
        return value != null && value.isArray() ? value : null;
    }

    private static JsonNode read(ObjectMapper json, String source) {
        if (source == null || source.isBlank()) return null;
        try { return json.readTree(source); }
        catch (JsonProcessingException error) { return null; }
    }
}
