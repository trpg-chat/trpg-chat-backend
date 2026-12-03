package chat.tabletop;

import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Set;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
class Feedback {
    private static final int PAGE_SIZE = 25;
    private static final Set<String> TYPES = Set.of("bug", "suggestion", "other");
    private final Database db;
    private final JdbcTemplate jdbc;

    Feedback(Database db, JdbcTemplate jdbc) {
        this.db = db;
        this.jdbc = jdbc;
    }

    record Draft(String type, String title, String description, String contact) {}

    @PostMapping("/feedback")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> submit(Accounts.Identity actor, @RequestBody Draft draft) {
        if (draft.type() == null || !TYPES.contains(draft.type())) {
            throw ApiException.invalid("请选择有效的反馈类型");
        }
        String title = Input.required(draft.title(), 100, "反馈标题");
        String description = Input.required(draft.description(), 4000, "反馈说明");
        String contact = draft.contact() == null || draft.contact().isBlank()
                ? null : Input.required(draft.contact(), 120, "联系方式");
        return db.one("""
                INSERT INTO user_feedback(user_id,type,title,description,contact)
                VALUES (?,?,?,?,?) RETURNING id,submitted_at
                """, actor.id(), draft.type(), title, description, contact);
    }

    @GetMapping("/admin/feedback")
    @PlatformAdmin
    @Transactional(readOnly = true)
    Map<String, Object> list(@RequestParam(defaultValue = "0") int page) {
        if (page < 0 || page > 100_000) throw ApiException.invalid("无效的页码");
        var rows = db.rows("""
                SELECT id,user_id,type,title,description,contact,submitted_at
                FROM user_feedback ORDER BY submitted_at DESC,id DESC LIMIT ? OFFSET ?
                """, PAGE_SIZE + 1, page * PAGE_SIZE);
        return Map.of("items", rows.stream().limit(PAGE_SIZE).toList(), "hasMore", rows.size() > PAGE_SIZE);
    }

    @GetMapping("/admin/feedback/export")
    @PlatformAdmin
    @Transactional(readOnly = true)
    void export(HttpServletResponse response) throws IOException {
        response.setContentType("text/csv");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.attachment().filename("feedback.csv").build().toString());
        var writer = new BufferedWriter(new OutputStreamWriter(response.getOutputStream(), StandardCharsets.UTF_8));
        writer.write("\uFEFFid,user_id,type,title,description,contact,submitted_at\r\n");
        jdbc.query(connection -> {
            var statement = connection.prepareStatement("""
                    SELECT id,user_id,type,title,description,contact,submitted_at
                    FROM user_feedback ORDER BY id
                    """);
            statement.setFetchSize(500);
            return statement;
        }, (RowCallbackHandler) row -> {
            try {
                writer.write(row.getLong("id") + "," + row.getLong("user_id") + ","
                        + csvText(row.getString("type")) + "," + csvText(row.getString("title")) + ","
                        + csvText(row.getString("description")) + "," + csvText(row.getString("contact")) + ","
                        + row.getObject("submitted_at", OffsetDateTime.class).toInstant() + "\r\n");
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        });
        writer.flush();
    }

    static String csvText(String value) {
        if (value == null) return "\"\"";
        int first = value.codePoints()
                .filter(character -> !Character.isWhitespace(character) && !Character.isSpaceChar(character)
                        && Character.getType(character) != Character.FORMAT)
                .findFirst().orElse(-1);
        boolean formula = first >= 0 && "=+-@＝＋－＠".indexOf(first) >= 0;
        boolean startsWithControl = !value.isEmpty() && "\t\r\n".indexOf(value.charAt(0)) >= 0;
        return "\"" + (formula || startsWithControl ? "'" : "") + value.replace("\"", "\"\"") + "\"";
    }
}
