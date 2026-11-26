package chat.tabletop;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.StreamSupport;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@Service
class Tabletop {
    static final int MAX_FILE_SIZE = 8 * 1024 * 1024;
    private static final int CHANNEL_FILE_QUOTA = 64 * 1024 * 1024;
    private static final int SERVER_FILE_QUOTA = 256 * 1024 * 1024;
    private static final String BINARY = MediaType.APPLICATION_OCTET_STREAM_VALUE;
    private static final List<String> DEFAULT_PANELS = List.of("MAP", "FILES", "BARRAGE");
    private static final String FILE_FIELDS = "f.id,f.name,f.content_type,f.size,f.uploader_id,u.name AS uploader_name,f.created_at";
    private static final String BARRAGE_FIELDS = "b.id,b.author_id,u.name AS author_name,b.body,b.created_at";

    record Changed(long channelId, boolean campaignDetails) {
        Changed(long channelId) { this(channelId, false); }
    }
    record Settings(List<String> panels, Long mapFileId) {}
    record State(List<String> panels, Long mapFileId, List<Map<String, Object>> files,
                 List<Map<String, Object>> barrage) {}

    private final Database db;
    private final Permissions permissions;
    private final RedisState redis;
    private final ApplicationEventPublisher events;

    Tabletop(Database db, Permissions permissions, RedisState redis, ApplicationEventPublisher events) {
        this.db = db;
        this.permissions = permissions;
        this.redis = redis;
        this.events = events;
    }

    @Transactional(readOnly = true)
    State state(long channel, long actor) {
        verifyKind(permissions.requireChannel(channel, actor, "VIEW_CHANNEL"));
        return readState(channel, settings(channel));
    }

    private State readState(long channel, Settings settings) {
        var files = db.rows("SELECT " + FILE_FIELDS + """
                 FROM tabletop_files f JOIN users u ON u.id=f.uploader_id
                 WHERE f.channel_id=? ORDER BY f.id DESC
                """, channel);
        var barrage = settings.panels().contains("BARRAGE")
                ? db.rows("SELECT * FROM (SELECT " + BARRAGE_FIELDS + """
                         FROM tabletop_barrage b JOIN users u ON u.id=b.author_id
                         WHERE b.channel_id=? ORDER BY b.id DESC LIMIT 100) recent ORDER BY id
                        """, channel)
                : List.<Map<String, Object>>of();
        return new State(settings.panels(), settings.mapFileId(), files, barrage);
    }

    @Transactional
    State updateSettings(long channel, long actor, JsonNode body) {
        verifyKind(permissions.lockChannel(channel, actor, "MANAGE_PANELS"));
        if (!body.isObject() || !body.has("panels") && !body.has("mapFileId")) {
            throw ApiException.invalid("请选择要更新的面板设置");
        }
        var current = settings(channel);
        var panels = body.has("panels") ? panels(body.get("panels")) : current.panels();
        Long mapFileId = current.mapFileId();
        if (body.has("mapFileId")) {
            var id = body.get("mapFileId");
            if (id.isNull()) {
                mapFileId = null;
            } else {
                if (!id.isIntegralNumber() || !id.canConvertToLong() || id.longValue() <= 0) {
                    throw ApiException.invalid("请选择有效的地图文件");
                }
                mapFileId = id.longValue();
                var file = db.one("SELECT content_type FROM tabletop_files WHERE channel_id=? AND id=?", channel, mapFileId);
                if (BINARY.equals(file.get("contentType"))) throw ApiException.invalid("地图须为 PNG 或 JPEG 图片");
            }
        }
        db.update("""
                INSERT INTO tabletop_settings(channel_id,panels,map_file_id)
                VALUES (?,string_to_array(?,','),?)
                ON CONFLICT (channel_id) DO UPDATE SET panels=EXCLUDED.panels,map_file_id=EXCLUDED.map_file_id
                """, channel, String.join(",", panels), mapFileId);
        events.publishEvent(new Changed(channel));
        return readState(channel, new Settings(panels, mapFileId));
    }

    @Transactional
    Map<String, Object> upload(long channel, long actor, MultipartFile file) {
        var room = permissions.lockChannel(channel, actor, "UPLOAD_FILES");
        verifyKind(room);
        var panels = settings(channel).panels();
        if (!panels.contains("MAP") && !panels.contains("FILES")) throw ApiException.missing();
        redis.limit("tabletop-upload", Long.toString(actor), 12, 60);
        if (file.isEmpty() || file.getSize() > MAX_FILE_SIZE) throw ApiException.invalid("文件大小须在 1 字节至 8 MiB 之间");
        var filename = Input.required(file.getOriginalFilename(), 160, "文件名").replaceAll("[\\p{Cntrl}/\\\\]", "_");
        var usage = db.one("""
                SELECT COALESCE(sum(f.size) FILTER (WHERE f.channel_id=?),0) AS channel_bytes,
                       COALESCE(sum(f.size),0) AS server_bytes,
                       count(*) FILTER (WHERE f.channel_id=?) AS channel_files
                FROM tabletop_files f JOIN channels c ON c.id=f.channel_id WHERE c.server_id=?
                """, channel, channel, room.get("serverId"));
        if ((long) usage.get("channelBytes") + file.getSize() > CHANNEL_FILE_QUOTA
                || (long) usage.get("serverBytes") + file.getSize() > SERVER_FILE_QUOTA
                || (long) usage.get("channelFiles") >= 100) {
            throw ApiException.invalid("已达到频道或服务器的文件容量上限");
        }
        byte[] contents;
        try {
            contents = file.getBytes();
        } catch (IOException error) {
            throw ApiException.invalid("无法读取上传文件");
        }
        var contentType = fileType(contents);
        var inserted = db.one("""
                INSERT INTO tabletop_files(channel_id,uploader_id,name,content_type,size,contents)
                VALUES (?,?,?,?,?,?) RETURNING id
                """, channel, actor, filename, contentType, contents.length, contents);
        var result = db.one("SELECT " + FILE_FIELDS
                + " FROM tabletop_files f JOIN users u ON u.id=f.uploader_id WHERE f.id=?", inserted.get("id"));
        events.publishEvent(new Changed(channel));
        return result;
    }

    @Transactional(readOnly = true)
    ResponseEntity<byte[]> file(long channel, long actor, long id, boolean download) {
        verifyKind(permissions.requireChannel(channel, actor, "VIEW_CHANNEL"));
        var file = db.one("SELECT name,content_type,contents FROM tabletop_files WHERE channel_id=? AND id=?", channel, id);
        var type = (String) file.get("contentType");
        var disposition = download || BINARY.equals(type) ? ContentDisposition.attachment() : ContentDisposition.inline();
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(download ? BINARY : type))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        disposition.filename((String) file.get("name"), StandardCharsets.UTF_8).build().toString())
                .header("X-Content-Type-Options", "nosniff")
                .body((byte[]) file.get("contents"));
    }

    @Transactional
    void deleteFile(long channel, long actor, long id) {
        verifyKind(permissions.lockChannel(channel, actor, "VIEW_CHANNEL"));
        var file = db.one("SELECT uploader_id FROM tabletop_files WHERE channel_id=? AND id=?", channel, id);
        if ((long) file.get("uploaderId") != actor) permissions.requireChannel(channel, actor, "MANAGE_PANELS");
        db.update("DELETE FROM tabletop_files WHERE channel_id=? AND id=?", channel, id);
        events.publishEvent(new Changed(channel));
    }

    @Transactional
    Map<String, Object> postBarrage(long channel, long actor, String body) {
        verifyKind(permissions.lockChannel(channel, actor, "SEND_BARRAGE"));
        if (!settings(channel).panels().contains("BARRAGE")) throw ApiException.missing();
        redis.limit("tabletop-barrage", Long.toString(actor), 8, 10);
        var inserted = db.one("""
                INSERT INTO tabletop_barrage(channel_id,author_id,body) VALUES (?,?,?) RETURNING id
                """, channel, actor, Input.required(body, 300, "弹幕"));
        var result = db.one("SELECT " + BARRAGE_FIELDS
                + " FROM tabletop_barrage b JOIN users u ON u.id=b.author_id WHERE b.id=?", inserted.get("id"));
        events.publishEvent(new Changed(channel));
        return result;
    }

    @Transactional
    void deleteBarrage(long channel, long actor, long id) {
        verifyKind(permissions.lockChannel(channel, actor, "VIEW_CHANNEL"));
        var entry = db.one("SELECT author_id FROM tabletop_barrage WHERE channel_id=? AND id=?", channel, id);
        if ((long) entry.get("authorId") != actor) permissions.requireChannel(channel, actor, "MANAGE_BARRAGE");
        db.update("DELETE FROM tabletop_barrage WHERE channel_id=? AND id=?", channel, id);
        events.publishEvent(new Changed(channel));
    }

    Settings settings(long channel) {
        return db.find("SELECT array_to_string(panels,',') AS panel_list,map_file_id FROM tabletop_settings WHERE channel_id=?",
                channel).map(row -> {
                    var list = (String) row.get("panelList");
                    return new Settings(list.isEmpty() ? List.of() : List.of(list.split(",")), (Long) row.get("mapFileId"));
                }).orElseGet(() -> new Settings(DEFAULT_PANELS, null));
    }

    private static List<String> panels(JsonNode value) {
        if (!value.isArray() || value.size() > DEFAULT_PANELS.size()) throw ApiException.invalid("面板配置无效");
        var panels = StreamSupport.stream(value.spliterator(), false)
                .map(node -> node.isTextual() ? node.textValue() : "").toList();
        Set<String> unique = new HashSet<>(panels);
        if (unique.size() != panels.size() || !DEFAULT_PANELS.containsAll(unique)) throw ApiException.invalid("面板配置无效");
        return panels;
    }

    private static void verifyKind(Map<String, Object> room) {
        if (!"TABLETOP".equals(room.get("kind"))) throw ApiException.missing();
    }

    private static String fileType(byte[] bytes) {
        if (bytes.length < 8) return BINARY;
        var isPng = (bytes[0] & 255) == 137 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G';
        var isJpeg = (bytes[0] & 255) == 255 && (bytes[1] & 255) == 216 && (bytes[2] & 255) == 255;
        if (!isPng && !isJpeg) return BINARY;
        try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) throw ApiException.invalid("图片无法读取");
            var reader = readers.next();
            try {
                reader.setInput(stream, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || width > 12000 || height > 12000 || (long) width * height > 30000000L) {
                    throw ApiException.invalid("地图图片不能超过 3000 万像素，每边最长 12000 像素");
                }
                return isPng ? MediaType.IMAGE_PNG_VALUE : MediaType.IMAGE_JPEG_VALUE;
            } finally {
                reader.dispose();
            }
        } catch (IOException error) {
            throw ApiException.invalid("图片无法读取");
        }
    }
}

@RestController
@RequestMapping("/api/channels/{channel}/tabletop")
class TabletopController {
    record BarrageInput(String body) {}

    private final Tabletop tabletop;

    TabletopController(Tabletop tabletop) {
        this.tabletop = tabletop;
    }

    @GetMapping
    Tabletop.State state(Accounts.Identity actor, @PathVariable long channel) {
        return tabletop.state(channel, actor.id());
    }

    @PatchMapping
    Tabletop.State settings(Accounts.Identity actor, @PathVariable long channel, @RequestBody JsonNode body) {
        return tabletop.updateSettings(channel, actor.id(), body);
    }

    @PostMapping(path = "/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    Map<String, Object> upload(Accounts.Identity actor, @PathVariable long channel, @RequestPart("file") MultipartFile file) {
        return tabletop.upload(channel, actor.id(), file);
    }

    @GetMapping("/files/{id}")
    ResponseEntity<byte[]> file(Accounts.Identity actor, @PathVariable long channel, @PathVariable long id,
                                @RequestParam(defaultValue = "false") boolean download) {
        return tabletop.file(channel, actor.id(), id, download);
    }

    @DeleteMapping("/files/{id}")
    void deleteFile(Accounts.Identity actor, @PathVariable long channel, @PathVariable long id) {
        tabletop.deleteFile(channel, actor.id(), id);
    }

    @PostMapping("/barrage")
    Map<String, Object> barrage(Accounts.Identity actor, @PathVariable long channel, @RequestBody BarrageInput input) {
        return tabletop.postBarrage(channel, actor.id(), input.body());
    }

    @DeleteMapping("/barrage/{id}")
    void deleteBarrage(Accounts.Identity actor, @PathVariable long channel, @PathVariable long id) {
        tabletop.deleteBarrage(channel, actor.id(), id);
    }
}
