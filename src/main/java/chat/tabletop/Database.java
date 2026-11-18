package chat.tabletop;

import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class Database {
    private static final Pattern UNDERSCORE = Pattern.compile("_([a-z])");
    private final JdbcTemplate jdbc;

    Database(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<Map<String, Object>> rows(String sql, Object... args) {
        return jdbc.query(sql, (rs, row) -> {
            var data = new LinkedHashMap<String, Object>();
            var columns = rs.getMetaData();
            for (int i = 1; i <= columns.getColumnCount(); i++) {
                String key = UNDERSCORE.matcher(columns.getColumnLabel(i))
                        .replaceAll(match -> match.group(1).toUpperCase(java.util.Locale.ROOT));
                Object value = rs.getObject(i);
                data.put(key, value instanceof Timestamp time ? time.toInstant() : value);
            }
            return data;
        }, args);
    }

    Optional<Map<String, Object>> find(String sql, Object... args) {
        return rows(sql, args).stream().findFirst();
    }

    Map<String, Object> one(String sql, Object... args) {
        return find(sql, args).orElseThrow(ApiException::missing);
    }

    int update(String sql, Object... args) {
        return jdbc.update(sql, args);
    }
}
