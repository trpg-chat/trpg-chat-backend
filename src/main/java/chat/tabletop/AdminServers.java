package chat.tabletop;

import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Service
class AdminServers {
    private static final int PAGE_SIZE = 25;
    private static final String COUNTS = """
            (SELECT count(*) FROM members WHERE server_id=s.id) AS member_count,
            (SELECT count(*) FROM channels WHERE server_id=s.id) AS channel_count
            """;
    private static final String SERVER_COLUMNS = "s.id,s.name,s.owner_id,u.name AS owner_name,s.disabled,s.created_at";
    private static final String SERVER_FROM = " FROM servers s JOIN users u ON u.id=s.owner_id ";
    private static final String SERVER_FILTER = """
            WHERE (?::boolean IS NULL OR s.disabled=?)
              AND (position(lower(?) in lower(s.name))>0 OR position(lower(?) in lower(u.name))>0
                   OR s.id::text=? OR s.owner_id::text=?)
            """;

    private final Database db;
    private final Rooms rooms;
    private final AuditLog audit;

    AdminServers(Database db, Rooms rooms, AuditLog audit) {
        this.db = db;
        this.rooms = rooms;
        this.audit = audit;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Map<String, Object> list(String q, String status, String sort, int page) {
        String query = search(q);
        String id = idQuery(query);
        Boolean disabled = switch (status) {
            case "" -> null;
            case "ACTIVE" -> false;
            case "DISABLED" -> true;
            default -> throw ApiException.invalid("无效的服务器状态");
        };
        String order = switch (sort) {
            case "recent" -> "s.created_at DESC,s.id DESC";
            case "oldest" -> "s.created_at,s.id";
            case "members" -> "member_count DESC,s.id DESC";
            default -> throw ApiException.invalid("无效的服务器排序");
        };

        int offset = offset(page);
        long total = (long) db.one("SELECT count(*) AS total" + SERVER_FROM + SERVER_FILTER,
                disabled, disabled, query, query, id, id).get("total");
        var items = db.rows("SELECT " + SERVER_COLUMNS + "," + COUNTS + SERVER_FROM + SERVER_FILTER
                + " ORDER BY " + order + " LIMIT ? OFFSET ?",
                disabled, disabled, query, query, id, id, PAGE_SIZE, offset);
        return Map.of("items", items, "total", total, "hasMore", total > (long) offset + items.size());
    }

    Map<String, Object> details(long id) {
        return db.one("SELECT " + SERVER_COLUMNS + ",s.realtime_pool," + COUNTS + SERVER_FROM + " WHERE s.id=?", id);
    }

    Map<String, Object> members(long id, String q, int page) {
        String query = search(q);
        requireServer(id);
        return page(db.rows("""
                SELECT u.id,u.name,u.banned,m.role
                FROM members m JOIN users u ON u.id=m.user_id
                WHERE m.server_id=? AND (position(lower(?) in lower(u.name))>0 OR u.id::text=?)
                ORDER BY CASE m.role WHEN 'OWNER' THEN 0 WHEN 'ADMIN' THEN 1 ELSE 2 END,u.id
                LIMIT ? OFFSET ?
                """, id, query, idQuery(query), PAGE_SIZE + 1, offset(page)));
    }

    Map<String, Object> channels(long id, int page) {
        requireServer(id);
        return page(db.rows("""
                SELECT c.id,c.name,c.private_channel,c.archived,g.name AS category_name
                FROM channels c LEFT JOIN categories g ON g.id=c.category_id AND g.server_id=c.server_id
                WHERE c.server_id=? ORDER BY g.position NULLS FIRST,g.id,c.position,c.id LIMIT ? OFFSET ?
                """, id, PAGE_SIZE + 1, offset(page)));
    }

    Map<String, Object> history(long id, int page) {
        requireServer(id);
        return page(db.rows("""
                SELECT a.id,a.action,u.name AS actor_name,a.reason,a.created_at
                FROM audit_log a JOIN users u ON u.id=a.actor_id
                WHERE a.target_type='SERVER' AND a.target_id=? ORDER BY a.id DESC LIMIT ? OFFSET ?
                """, id, PAGE_SIZE + 1, offset(page)));
    }

    @Transactional
    void setDisabled(long actor, long id, boolean disabled, String reason) {
        String note = Input.required(reason, 500, "操作原因");
        var server = lockServer(id);
        if (Boolean.valueOf(disabled).equals(server.get("disabled"))) return;
        db.update("UPDATE servers SET disabled=? WHERE id=?", disabled, id);
        audit.record(actor, disabled ? "DISABLE_SERVER" : "ENABLE_SERVER", "SERVER", id, (String) server.get("name"), note);
        if (disabled) rooms.changed();
        else rooms.changed(id);
    }

    @Transactional
    void rename(long actor, long id, String name, String reason) {
        String next = Input.required(name, 60, "服务器名称");
        String note = Input.required(reason, 500, "操作原因");
        String previous = (String) lockServer(id).get("name");
        if (next.equals(previous)) return;
        db.update("UPDATE servers SET name=? WHERE id=?", next, id);
        audit.record(actor, "RENAME_SERVER", "SERVER", id, next,
                note + "\n名称由「" + previous + "」改为「" + next + "」。");
        rooms.changed(id);
    }

    @Transactional
    void transfer(long actor, long id, long expectedOwner, long newOwner, String reason) {
        String note = Input.required(reason, 500, "操作原因");
        var server = lockServer(id);
        if (db.find("SELECT id FROM public_campaigns WHERE server_id=?", id).isPresent()) {
            throw ApiException.invalid("公共跑团房间不支持通过服务器移交服主");
        }
        long owner = (long) server.get("ownerId");
        if (owner == newOwner) return;
        if (owner != expectedOwner) throw new ApiException(409, "服主已变更，请重新打开详情确认");
        // Follow account moderation's ID order when locking the recipient and the audit actor.
        db.rows("SELECT id FROM users WHERE id IN (?,?) ORDER BY id FOR SHARE", actor, newOwner);
        var target = db.find("""
                SELECT u.name,u.banned FROM members m JOIN users u ON u.id=m.user_id
                WHERE m.server_id=? AND m.user_id=?
                """, id, newOwner).orElseThrow(() -> ApiException.invalid("新服主必须是服务器的现有成员"));
        if (Boolean.TRUE.equals(target.get("banned"))) throw ApiException.invalid("无法将服务器移交给已封禁账号");

        if (db.update("UPDATE members SET role='ADMIN' WHERE server_id=? AND user_id=? AND role='OWNER'", id, owner) != 1
                || db.update("UPDATE members SET role='OWNER' WHERE server_id=? AND user_id=? AND role<>'OWNER'", id, newOwner) != 1) {
            throw new ApiException(409, "服务器的成员角色已变更，请重新打开详情确认");
        }
        db.update("UPDATE servers SET owner_id=? WHERE id=?", newOwner, id);
        audit.record(actor, "TRANSFER_SERVER_OWNERSHIP", "SERVER", id, (String) server.get("name"),
                note + "\n原服主 #" + owner + " 改为管理员，新服主为「" + target.get("name") + "」#" + newOwner + "。");
        rooms.changed(id);
    }

    private Map<String, Object> lockServer(long id) {
        return db.one("SELECT name,owner_id,disabled FROM servers WHERE id=? FOR UPDATE", id);
    }

    private void requireServer(long id) {
        db.one("SELECT id FROM servers WHERE id=?", id);
    }

    private static int offset(int page) {
        if (page < 0 || page > 100_000) throw ApiException.invalid("无效的页码");
        return page * PAGE_SIZE;
    }

    private static String search(String value) {
        if (value.length() > 100 || value.indexOf(0) >= 0) throw ApiException.invalid("搜索内容过长或格式无效");
        return value.strip();
    }

    private static String idQuery(String query) {
        return query.startsWith("#") ? query.substring(1) : query;
    }

    private static Map<String, Object> page(List<Map<String, Object>> rows) {
        boolean hasMore = rows.size() > PAGE_SIZE;
        return Map.of("items", hasMore ? rows.subList(0, PAGE_SIZE) : rows, "hasMore", hasMore);
    }
}

@RestController
@PlatformAdmin
@RequestMapping("/api/admin/servers")
class AdminServersController {
    private final AdminServers servers;

    AdminServersController(AdminServers servers) {
        this.servers = servers;
    }

    record StatusInput(Boolean disabled, String reason) {}
    record NameInput(String name, String reason) {}
    record TransferInput(Long expectedOwnerId, Long newOwnerId, String reason) {}

    @GetMapping
    Map<String, Object> list(@RequestParam(defaultValue = "") String q,
                             @RequestParam(defaultValue = "") String status,
                             @RequestParam(defaultValue = "recent") String sort,
                             @RequestParam(defaultValue = "0") int page) {
        return servers.list(q, status, sort, page);
    }

    @GetMapping("/{id}")
    Map<String, Object> details(@PathVariable long id) {
        return servers.details(id);
    }

    @GetMapping("/{id}/members")
    Map<String, Object> members(@PathVariable long id, @RequestParam(defaultValue = "") String q,
                                @RequestParam(defaultValue = "0") int page) {
        return servers.members(id, q, page);
    }

    @GetMapping("/{id}/channels")
    Map<String, Object> channels(@PathVariable long id, @RequestParam(defaultValue = "0") int page) {
        return servers.channels(id, page);
    }

    @GetMapping("/{id}/audit")
    Map<String, Object> history(@PathVariable long id, @RequestParam(defaultValue = "0") int page) {
        return servers.history(id, page);
    }

    @PatchMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void status(Accounts.Identity actor, @PathVariable long id, @RequestBody StatusInput body) {
        if (body.disabled() == null) throw ApiException.invalid("请选择服务器状态");
        servers.setDisabled(actor.id(), id, body.disabled(), body.reason());
    }

    @PatchMapping("/{id}/name")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void rename(Accounts.Identity actor, @PathVariable long id, @RequestBody NameInput body) {
        servers.rename(actor.id(), id, body.name(), body.reason());
    }

    @PatchMapping("/{id}/owner")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void transfer(Accounts.Identity actor, @PathVariable long id, @RequestBody TransferInput body) {
        if (body.expectedOwnerId() == null || body.expectedOwnerId() <= 0
                || body.newOwnerId() == null || body.newOwnerId() <= 0) {
            throw ApiException.invalid("请选择有效的新服主");
        }
        servers.transfer(actor.id(), id, body.expectedOwnerId(), body.newOwnerId(), body.reason());
    }
}
