package chat.tabletop;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.annotation.JsonRawValue;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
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
import org.springframework.web.bind.annotation.PutMapping;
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
    enum UploadKind {
        FILE, MAP, MAP_EMBEDDED_GRID, MAP_GRID_OVERLAY, GRID_MAP, TOKEN_IMAGE;

        static UploadKind map(String gridMode) {
            return switch (gridMode) {
                case "off" -> MAP;
                case "embedded" -> MAP_EMBEDDED_GRID;
                case "overlay" -> MAP_GRID_OVERLAY;
                default -> throw ApiException.invalid("请选择有效的地图网格模式");
            };
        }
    }
    record MapPing(String id, long fileId, long authorId, String authorName, double x, double y, long expiresAt) {}
    record MapPingSent(long channelId, MapPing ping) {}
    record Grid(int cellSize, int offsetX, int offsetY, boolean visible, boolean enabled) {}
    record Annotation(long id, String kind, String label, @JsonRawValue String points) {}
    record MapScene(long fileId, Grid grid, List<Map<String, Object>> tokens, List<Annotation> annotations, boolean encounterEnabled) {}
    record State(List<String> panels, Long mapFileId, List<Map<String, Object>> files,
                 List<Map<String, Object>> barrage, MapScene mapScene, boolean supportsGridCreation, boolean supportsTokenImages,
                 boolean supportsGridUploadModes) {}

    private final Database db;
    private final MapEncounter encounter;
    private final Permissions permissions;
    private final RedisState redis;
    private final ApplicationEventPublisher events;

    Tabletop(Database db, Permissions permissions, RedisState redis, ApplicationEventPublisher events) {
        this.db = db;
        this.encounter = new MapEncounter(db);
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
                 WHERE f.channel_id=? AND f.token_id IS NULL ORDER BY f.id DESC
                """, channel);
        var barrage = settings.panels().contains("BARRAGE")
                ? db.rows("SELECT * FROM (SELECT " + BARRAGE_FIELDS + """
                         FROM tabletop_barrage b JOIN users u ON u.id=b.author_id
                         WHERE b.channel_id=? ORDER BY b.id DESC LIMIT 100) recent ORDER BY id
                        """, channel)
                : List.<Map<String, Object>>of();
        var scene = settings.mapFileId() != null && settings.panels().contains("MAP")
                ? mapScene(channel, settings.mapFileId()) : null;
        return new State(settings.panels(), settings.mapFileId(), files, barrage, scene, true, true, true);
    }

    private MapScene mapScene(long channel, long fileId) {
        var modes = db.find("""
                SELECT f.encounter_enabled,g.cell_size,g.offset_x,g.offset_y,g.visible,g.enabled
                FROM tabletop_files f LEFT JOIN tabletop_map_grids g ON g.channel_id=f.channel_id AND g.file_id=f.id
                WHERE f.channel_id=? AND f.id=?
                """, channel, fileId).orElse(null);
        if (modes == null) return null;
        var grid = modes.get("cellSize") == null ? new Grid(64, 0, 0, false, false)
                : new Grid((int) modes.get("cellSize"), (int) modes.get("offsetX"), (int) modes.get("offsetY"),
                        (boolean) modes.get("visible"), (boolean) modes.get("enabled") || (boolean) modes.get("visible"));
        var tokens = db.rows("""
                SELECT t.id,t.label,t.color,t.x,t.y,t.size_cells,t.status_text,t.initiative,t.active_round,t.profile_version,t.controller_id,
                       f.id AS image_file_id
                FROM tabletop_map_tokens t LEFT JOIN tabletop_files f ON f.channel_id=t.channel_id AND f.token_id=t.id
                WHERE t.channel_id=? AND t.file_id=? ORDER BY t.id
                """, channel, fileId);
        var annotations = db.rows("""
                SELECT id,kind,label,points::text AS points FROM tabletop_map_annotations
                WHERE channel_id=? AND file_id=? ORDER BY id
                """, channel, fileId).stream().map(row -> new Annotation((long) row.get("id"),
                (String) row.get("kind"), (String) row.get("label"), (String) row.get("points"))).toList();
        return new MapScene(fileId, grid, tokens, annotations, (boolean) modes.get("encounterEnabled"));
    }

    @Transactional
    MapPing ping(long channel, long actor, long fileId, JsonNode body) {
        var room = lockMap(channel, actor, fileId, Permissions.VIEW_CHANNEL);
        var grants = (List<?>) room.get("permissions");
        if (!grants.contains(Permissions.MANAGE_PANELS) && !grants.contains(Permissions.SEND_MESSAGES)
                && db.find("SELECT id FROM tabletop_map_tokens WHERE channel_id=? AND file_id=? AND controller_id=? LIMIT 1",
                    channel, fileId, actor).isEmpty()) throw ApiException.forbidden();
        double x = coordinate(body.path("x")), y = coordinate(body.path("y"));
        redis.limit("map-ping", Long.toString(actor), 4, 10);
        var name = (String) db.one("SELECT name FROM users WHERE id=?", actor).get("name");
        var ping = new MapPing(UUID.randomUUID().toString(), fileId, actor, name, x, y, System.currentTimeMillis() + 6000);
        events.publishEvent(new MapPingSent(channel, ping));
        return ping;
    }

    @Transactional
    void addAnnotation(long channel, long actor, long fileId, JsonNode body) {
        lockMap(channel, actor, fileId);
        var kind = body.path("kind").asText();
        var points = annotationPoints(kind, body.path("points"));
        var label = Input.required(body.path("label").textValue(), 40, "标绘名称");
        var count = db.one("SELECT count(*) AS total FROM tabletop_map_annotations WHERE channel_id=? AND file_id=?", channel, fileId);
        if ((long) count.get("total") >= 100) throw ApiException.invalid("每张地图最多可保存 100 条标绘");
        db.update("INSERT INTO tabletop_map_annotations(channel_id,file_id,kind,label,points) VALUES (?,?,?,?,?::jsonb)",
                channel, fileId, kind, label, points.toString());
        events.publishEvent(new Changed(channel));
    }

    static JsonNode annotationPoints(String kind, JsonNode input) {
        int count = input.size();
        boolean validCount = input.isArray() && switch (kind) {
            case "pin" -> count == 1;
            case "route" -> count >= 2 && count <= 64;
            case "fog" -> count == 2;
            default -> false;
        };
        if (!validCount) throw ApiException.invalid("标绘类型或点数无效");
        var points = JsonNodeFactory.instance.arrayNode();
        double previousX = -1, previousY = -1;
        for (var point : input) {
            double x = coordinate(point.path("x")), y = coordinate(point.path("y"));
            if ("fog".equals(kind) && (previousX == x || previousY == y)) {
                throw ApiException.invalid("请选择遮罩的两个对角");
            }
            if (previousX == x && previousY == y) throw ApiException.invalid("相邻标绘点不能重合");
            points.addObject().put("x", x).put("y", y);
            previousX = x;
            previousY = y;
        }
        return points;
    }

    @Transactional
    void removeAnnotation(long channel, long actor, long fileId, long id) {
        lockMap(channel, actor, fileId);
        if (db.update("DELETE FROM tabletop_map_annotations WHERE channel_id=? AND file_id=? AND id=?", channel, fileId, id) == 0) {
            throw ApiException.missing();
        }
        events.publishEvent(new Changed(channel));
    }

    @Transactional
    void updateGrid(long channel, long actor, long fileId, JsonNode body) {
        lockMap(channel, actor, fileId);
        var size = body.path("cellSize");
        var visible = body.path("visible");
        var enabled = body.path("enabled");
        if (body.has("enabled") && !enabled.isBoolean()) throw ApiException.invalid("请选择是否启用网格");
        Boolean logicalGrid = enabled.isBoolean() ? enabled.booleanValue() : null;
        if (!size.isIntegralNumber() || !size.canConvertToInt() || size.intValue() < 8 || size.intValue() > 2000 || !visible.isBoolean()) {
            throw ApiException.invalid("网格边长须为 8 至 2000 像素之间的整数");
        }
        int cellSize = size.intValue();
        int offsetX = gridOffset(body.path("offsetX"), cellSize);
        int offsetY = gridOffset(body.path("offsetY"), cellSize);
        db.update("""
                INSERT INTO tabletop_map_grids(channel_id,file_id,cell_size,offset_x,offset_y,visible,enabled)
                VALUES (?,?,?,?,?,?,COALESCE(?::boolean,true))
                ON CONFLICT (channel_id,file_id) DO UPDATE SET cell_size=EXCLUDED.cell_size,offset_x=EXCLUDED.offset_x,
                    offset_y=EXCLUDED.offset_y,visible=EXCLUDED.visible,
                    enabled=COALESCE(?::boolean,tabletop_map_grids.enabled OR EXCLUDED.visible)
                """, channel, fileId, cellSize, offsetX, offsetY, visible.booleanValue() && !Boolean.FALSE.equals(logicalGrid),
                logicalGrid, logicalGrid);
        events.publishEvent(new Changed(channel));
    }

    private static int gridOffset(JsonNode value, int size) {
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 0 || value.intValue() >= size) {
            throw ApiException.invalid("网格偏移须为小于每格边长的非负整数");
        }
        return value.intValue();
    }

    @Transactional
    void addToken(long channel, long actor, long fileId, JsonNode body) {
        lockMap(channel, actor, fileId);
        insertToken(channel, fileId, body);
        events.publishEvent(new Changed(channel));
    }

    private long insertToken(long channel, long fileId, JsonNode body) {
        var count = db.one("SELECT count(*) AS total FROM tabletop_map_tokens WHERE channel_id=? AND file_id=?", channel, fileId);
        if ((long) count.get("total") >= 100) throw ApiException.invalid("每张地图最多可放置 100 个标记");
        var label = Input.required(body.path("label").textValue(), 40, "标记名称");
        var color = MapEncounter.color(body.path("color"));
        return (long) db.one("INSERT INTO tabletop_map_tokens(channel_id,file_id,label,color,x,y) VALUES (?,?,?,?,?,?) RETURNING id",
                channel, fileId, label, color, coordinate(body.path("x")), coordinate(body.path("y"))).get("id");
    }

    @Transactional
    void addImageToken(long channel, long actor, long fileId, JsonNode body, MultipartFile image) {
        lockMap(channel, actor, fileId);
        var room = permissions.requireChannel(channel, actor, Permissions.UPLOAD_FILES);
        long token = insertToken(channel, fileId, body);
        storeFile(channel, actor, (long) room.get("serverId"), image, UploadKind.TOKEN_IMAGE, token);
        events.publishEvent(new Changed(channel));
    }

    @Transactional
    void changeTokenImage(long channel, long actor, long fileId, long tokenId, long previous, MultipartFile image) {
        var room = lockMap(channel, actor, fileId, Permissions.MANAGE_PANELS);
        if (image != null) permissions.requireChannel(channel, actor, Permissions.UPLOAD_FILES);
        var current = db.one("""
                SELECT COALESCE(f.id,0) AS previous FROM tabletop_map_tokens t
                LEFT JOIN tabletop_files f ON f.channel_id=t.channel_id AND f.token_id=t.id
                WHERE t.channel_id=? AND t.file_id=? AND t.id=?
                """, channel, fileId, tokenId);
        if (previous != (long) current.get("previous")) throw new ApiException(409, "棋子图片已更改，请刷新后重试");
        if (previous != 0) db.update("DELETE FROM tabletop_files WHERE channel_id=? AND token_id=? AND id=?", channel,tokenId,previous);
        if (image != null) storeFile(channel, actor, (long) room.get("serverId"), image, UploadKind.TOKEN_IMAGE, tokenId);
        events.publishEvent(new Changed(channel));
    }

    @Transactional
    void moveToken(long channel, long actor, long fileId, long tokenId, JsonNode body) {
        var room = lockMap(channel, actor, fileId, Permissions.VIEW_CHANNEL);
        if (!((List<?>) room.get("permissions")).contains(Permissions.MANAGE_PANELS)) {
            var token = db.one("SELECT controller_id FROM tabletop_map_tokens WHERE channel_id=? AND file_id=? AND id=?",
                    channel, fileId, tokenId);
            if (!Long.valueOf(actor).equals(token.get("controllerId"))) throw ApiException.forbidden();
        }
        if (db.update("UPDATE tabletop_map_tokens SET x=?,y=? WHERE channel_id=? AND file_id=? AND id=?",
                coordinate(body.path("x")), coordinate(body.path("y")), channel, fileId, tokenId) == 0) throw ApiException.missing();
        events.publishEvent(new Changed(channel));
    }

    @Transactional
    void updateTokenProfile(long channel, long actor, long fileId, long tokenId, JsonNode body) {
        lockMap(channel, actor, fileId);
        Long controller = null;
        if (body.hasNonNull("controllerId")) {
            var value = body.path("controllerId");
            if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() <= 0) {
                throw ApiException.invalid("请选择可访问此频道的成员");
            }
            controller = value.longValue();
            permissions.requireChannel(channel, controller, Permissions.VIEW_CHANNEL);
        }
        encounter.updateProfile(channel, fileId, tokenId, body);
        if (body.has("controllerId")) db.update("UPDATE tabletop_map_tokens SET controller_id=? WHERE channel_id=? AND file_id=? AND id=?",
                controller, channel, fileId, tokenId);
        events.publishEvent(new Changed(channel));
    }

    @Transactional
    void updateEncounter(long channel, long actor, long fileId, JsonNode body) {
        lockMap(channel, actor, fileId);
        var enabled = body.path("enabled");
        if (!enabled.isBoolean()) throw ApiException.invalid("请选择是否启用遭遇");
        db.update("UPDATE tabletop_files SET encounter_enabled=? WHERE channel_id=? AND id=?", enabled.booleanValue(), channel, fileId);
        events.publishEvent(new Changed(channel));
    }

    @Transactional
    void changeTurn(long channel, long actor, long fileId, JsonNode body) {
        lockMap(channel, actor, fileId);
        if (!encounter.enabled(channel, fileId)) throw new ApiException(409, "此地图的遭遇已关闭");
        encounter.changeTurn(channel, fileId, body);
        events.publishEvent(new Changed(channel));
    }

    @Transactional
    void removeToken(long channel, long actor, long fileId, long tokenId) {
        lockMap(channel, actor, fileId);
        encounter.leaveOrder(channel, fileId, tokenId);
        if (db.update("DELETE FROM tabletop_map_tokens WHERE channel_id=? AND file_id=? AND id=?", channel, fileId, tokenId) == 0) {
            throw ApiException.missing();
        }
        events.publishEvent(new Changed(channel));
    }

    private void lockMap(long channel, long actor, long fileId) {
        lockMap(channel, actor, fileId, Permissions.MANAGE_PANELS);
    }

    private Map<String,Object> lockMap(long channel, long actor, long fileId, String permission) {
        var room = permissions.lockChannel(channel, actor, permission);
        verifyKind(room);
        var settings = settings(channel);
        if (!settings.panels().contains("MAP")) throw ApiException.missing();
        if (settings.mapFileId() == null || settings.mapFileId() != fileId) throw new ApiException(409, "当前地图已切换，请刷新后重试");
        return room;
    }

    private static double coordinate(JsonNode value) {
        double position = value.doubleValue();
        if (!value.isNumber() || !Double.isFinite(position) || position < 0 || position > 1) throw ApiException.invalid("标记位置必须在地图内");
        return position;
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
                var file = db.one("SELECT content_type FROM tabletop_files WHERE channel_id=? AND id=? AND token_id IS NULL", channel, mapFileId);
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
    Map<String, Object> upload(long channel, long actor, MultipartFile file, UploadKind kind) {
        boolean activateMap = kind != UploadKind.FILE;
        var room = permissions.lockChannel(channel, actor, "UPLOAD_FILES");
        verifyKind(room);
        var panels = settings(channel).panels();
        if (activateMap) {
            permissions.requireChannel(channel, actor, "MANAGE_PANELS");
            if (!panels.contains("MAP")) throw ApiException.missing();
        } else if (!panels.contains("MAP") && !panels.contains("FILES")) throw ApiException.missing();
        long id = storeFile(channel, actor, (long) room.get("serverId"), file, kind, null);
        if (activateMap) db.update("""
                INSERT INTO tabletop_settings(channel_id,map_file_id) VALUES (?,?)
                ON CONFLICT (channel_id) DO UPDATE SET map_file_id=EXCLUDED.map_file_id
                """, channel, id);
        if (kind == UploadKind.GRID_MAP || kind == UploadKind.MAP_GRID_OVERLAY || kind == UploadKind.MAP_EMBEDDED_GRID) db.update("""
                INSERT INTO tabletop_map_grids(channel_id,file_id,cell_size,offset_x,offset_y,visible,enabled)
                VALUES (?,?,64,0,0,?,true)
                """, channel, id, kind != UploadKind.MAP_EMBEDDED_GRID);
        var result = db.one("SELECT " + FILE_FIELDS
                + " FROM tabletop_files f JOIN users u ON u.id=f.uploader_id WHERE f.id=?", id);
        events.publishEvent(new Changed(channel));
        return result;
    }

    private long storeFile(long channel, long actor, long server, MultipartFile file, UploadKind kind, Long tokenId) {
        redis.limit("tabletop-upload", Long.toString(actor), 12, 60);
        if (file.isEmpty() || file.getSize() > MAX_FILE_SIZE) throw ApiException.invalid("文件大小须在 1 字节至 8 MiB 之间");
        var filename = Input.required(file.getOriginalFilename(), 160, "文件名").replaceAll("[\\p{Cntrl}/\\\\]", "_");
        var usage = db.one("""
                SELECT COALESCE(sum(f.size) FILTER (WHERE f.channel_id=?),0) AS channel_bytes,
                       COALESCE(sum(f.size),0) AS server_bytes,
                       count(*) FILTER (WHERE f.channel_id=?) AS channel_files
                FROM tabletop_files f JOIN channels c ON c.id=f.channel_id WHERE c.server_id=?
                """, channel, channel, server);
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
        var contentType = fileType(contents, kind);
        if (kind == UploadKind.TOKEN_IMAGE && !MediaType.IMAGE_PNG_VALUE.equals(contentType)) throw ApiException.invalid("棋子图片须为 PNG");
        if (kind != UploadKind.FILE && BINARY.equals(contentType)) throw ApiException.invalid("地图须为 PNG 或 JPEG 图片");
        return (long) db.one("""
                INSERT INTO tabletop_files(channel_id,uploader_id,name,content_type,size,contents,token_id)
                VALUES (?,?,?,?,?,?,?) RETURNING id
                """, channel, actor, filename, contentType, contents.length, contents, tokenId).get("id");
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
        var file = db.one("SELECT uploader_id FROM tabletop_files WHERE channel_id=? AND id=? AND token_id IS NULL", channel, id);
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

    private static String fileType(byte[] bytes, UploadKind kind) {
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
                if (kind == UploadKind.TOKEN_IMAGE && isPng) {
                    var validation = reader.getDefaultReadParam();
                    validation.setSourceSubsampling(Math.max(1, width / 128), Math.max(1, height / 128), 0, 0);
                    reader.read(0, validation).flush();
                }
                if (kind == UploadKind.GRID_MAP && (!isPng || width % 64 != 0 || height % 64 != 0 || width > 4096 || height > 4096)) {
                    throw ApiException.invalid("网格底图须为每格 64 像素、行列各 1 至 64 格的 PNG 图片");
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
        return tabletop.upload(channel, actor.id(), file, Tabletop.UploadKind.FILE);
    }

    @PostMapping(path = "/maps", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    Map<String, Object> uploadMap(Accounts.Identity actor, @PathVariable long channel, @RequestPart("file") MultipartFile file,
                                  @RequestParam(defaultValue = "off") String gridMode) {
        var result = tabletop.upload(channel, actor.id(), file, Tabletop.UploadKind.map(gridMode));
        result.put("gridMode", gridMode);
        return result;
    }

    @PostMapping(path = "/maps/grid", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    Map<String, Object> newGridMap(Accounts.Identity actor, @PathVariable long channel, @RequestPart("file") MultipartFile file) {
        return tabletop.upload(channel, actor.id(), file, Tabletop.UploadKind.GRID_MAP);
    }

    @PutMapping("/maps/{fileId}/grid")
    void updateGrid(Accounts.Identity actor, @PathVariable long channel, @PathVariable long fileId, @RequestBody JsonNode body) {
        tabletop.updateGrid(channel, actor.id(), fileId, body);
    }

    @PostMapping("/maps/{fileId}/tokens")
    void addToken(Accounts.Identity actor, @PathVariable long channel, @PathVariable long fileId, @RequestBody JsonNode body) {
        tabletop.addToken(channel, actor.id(), fileId, body);
    }

    @PatchMapping("/maps/{fileId}/tokens/{tokenId}")
    void moveToken(Accounts.Identity actor, @PathVariable long channel, @PathVariable long fileId, @PathVariable long tokenId, @RequestBody JsonNode body) {
        tabletop.moveToken(channel, actor.id(), fileId, tokenId, body);
    }

    @PostMapping(path="/maps/{fileId}/tokens/png", consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    void addImageToken(Accounts.Identity actor, @PathVariable long channel, @PathVariable long fileId,
                       @RequestPart("token") JsonNode token, @RequestPart("file") MultipartFile image) {
        tabletop.addImageToken(channel, actor.id(), fileId, token, image);
    }

    @PutMapping(path="/maps/{fileId}/tokens/{tokenId}/image", consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    void setTokenImage(Accounts.Identity actor, @PathVariable long channel, @PathVariable long fileId, @PathVariable long tokenId,
                       @RequestParam long previous, @RequestPart("file") MultipartFile image) {
        tabletop.changeTokenImage(channel, actor.id(), fileId, tokenId, previous, image);
    }

    @DeleteMapping("/maps/{fileId}/tokens/{tokenId}/image")
    void clearTokenImage(Accounts.Identity actor, @PathVariable long channel, @PathVariable long fileId, @PathVariable long tokenId,
                         @RequestParam long previous) {
        tabletop.changeTokenImage(channel, actor.id(), fileId, tokenId, previous, null);
    }

    @PutMapping("/maps/{fileId}/tokens/{tokenId}/profile")
    void updateTokenProfile(Accounts.Identity actor, @PathVariable long channel, @PathVariable long fileId, @PathVariable long tokenId, @RequestBody JsonNode body) {
        tabletop.updateTokenProfile(channel, actor.id(), fileId, tokenId, body);
    }

    @PutMapping("/maps/{fileId}/encounter")
    void updateEncounter(Accounts.Identity actor, @PathVariable long channel, @PathVariable long fileId, @RequestBody JsonNode body) {
        tabletop.updateEncounter(channel, actor.id(), fileId, body);
    }

    @PutMapping("/maps/{fileId}/turn")
    void changeTurn(Accounts.Identity actor, @PathVariable long channel, @PathVariable long fileId, @RequestBody JsonNode body) {
        tabletop.changeTurn(channel, actor.id(), fileId, body);
    }

    @DeleteMapping("/maps/{fileId}/tokens/{tokenId}")
    void removeToken(Accounts.Identity actor, @PathVariable long channel, @PathVariable long fileId, @PathVariable long tokenId) {
        tabletop.removeToken(channel, actor.id(), fileId, tokenId);
    }

    @PostMapping("/maps/{fileId}/pings")
    Tabletop.MapPing ping(Accounts.Identity actor, @PathVariable long channel, @PathVariable long fileId, @RequestBody JsonNode body) {
        return tabletop.ping(channel, actor.id(), fileId, body);
    }

    @PostMapping("/maps/{fileId}/annotations")
    void addAnnotation(Accounts.Identity actor, @PathVariable long channel, @PathVariable long fileId, @RequestBody JsonNode body) {
        tabletop.addAnnotation(channel, actor.id(), fileId, body);
    }

    @DeleteMapping("/maps/{fileId}/annotations/{id}")
    void removeAnnotation(Accounts.Identity actor, @PathVariable long channel, @PathVariable long fileId, @PathVariable long id) {
        tabletop.removeAnnotation(channel, actor.id(), fileId, id);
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
