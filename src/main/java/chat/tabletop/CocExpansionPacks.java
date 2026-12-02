package chat.tabletop;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@Service
class CocExpansionPacks {
    private static final String ACCESSIBLE = """
            FROM coc_library_groups g JOIN users u ON u.id=g.owner_id
            LEFT JOIN coc_library_group_access a ON a.group_id=g.id AND a.user_id=?
            """;
    private static final String CAN_READ = """
            (g.owner_id=? OR (NOT u.banned AND (g.is_public OR a.direct_access OR a.link_token=g.share_token)))
            """;
    private final Database db;
    private final CocLibrary library;
    private final CocLibraryGroups groups;

    CocExpansionPacks(Database db, CocLibrary library, CocLibraryGroups groups) {
        this.db = db;
        this.library = library;
        this.groups = groups;
    }

    record Pack(long id, int revision, String name, String description, String owner, boolean own,
                boolean publicPack, boolean shared, List<CocLibrary.Entry> entries) {}
    record Recipient(long id, String name) {}
    record Sharing(boolean publicPack, UUID token, List<Recipient> recipients) {}
    record Visibility(boolean publicPack) {}
    record Invite(String account) {}
    record Claim(UUID token) {}
    record Claimed(long id) {}

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    List<Pack> list(long actor) {
        var packs = db.rows("""
                SELECT g.id,g.revision,g.name,g.description,u.name AS owner,g.owner_id,g.is_public,
                    COALESCE(a.direct_access OR a.link_token=g.share_token,false) AS shared
                """ + ACCESSIBLE + " WHERE " + CAN_READ + " ORDER BY g.owner_id=? DESC,g.name,g.id", actor, actor, actor);
        var entries = new HashMap<Long, List<CocLibrary.Entry>>();
        for (var row : db.rows("""
                SELECT m.group_id,e.id,e.kind,e.data::text AS data,e.revision
                """ + ACCESSIBLE + """
                JOIN coc_library_group_entries m ON m.group_id=g.id
                JOIN coc_library_entries e ON e.id=m.entry_id
                WHERE
                """ + CAN_READ + " ORDER BY m.group_id,m.position", actor, actor))
            entries.computeIfAbsent((long) row.get("groupId"), ignored -> new ArrayList<>()).add(library.decode(row));
        return packs.stream().map(row -> pack(row, actor, entries)).toList();
    }

    @Transactional(readOnly = true)
    CocLibrary.Entry entry(long actor, long pack, long id) {
        return library.decode(db.one("""
                SELECT e.id,e.kind,e.data::text AS data,e.revision
                """ + ACCESSIBLE + """
                JOIN coc_library_group_entries m ON m.group_id=g.id
                JOIN coc_library_entries e ON e.id=m.entry_id
                WHERE g.id=? AND e.id=? AND
                """ + CAN_READ, actor, pack, id, actor));
    }

    @Transactional
    CocLibrary.Entry addEntry(long actor, long pack, int revision, CocLibrary.InputEntry input) {
        groups.lock(actor, pack, revision);
        var position = db.one("""
                SELECT count(*) AS size,COALESCE(max(position),-1)+1 AS next_position
                FROM coc_library_group_entries WHERE group_id=?
                """, pack);
        if ((long) position.get("size") >= CocLibraryGroups.MAX_ENTRIES)
            throw ApiException.invalid("扩展包已达到 " + CocLibraryGroups.MAX_ENTRIES + " 条资料");
        var entry = library.create(actor, input);
        db.update("INSERT INTO coc_library_group_entries(group_id,entry_id,position) VALUES (?,?,?)",
                pack, entry.id(), position.get("nextPosition"));
        db.update("UPDATE coc_library_groups SET revision=revision+1 WHERE id=?", pack);
        return entry;
    }

    @Transactional(readOnly = true)
    Sharing sharing(long actor, long pack) {
        return sharing(pack, db.one("SELECT is_public,share_token FROM coc_library_groups WHERE id=? AND owner_id=?", pack, actor));
    }

    @Transactional
    Sharing visibility(long actor, long pack, boolean publicPack) {
        return sharing(pack, db.one("""
                UPDATE coc_library_groups SET is_public=? WHERE id=? AND owner_id=? RETURNING is_public,share_token
                """, publicPack, pack, actor));
    }

    @Transactional
    Sharing link(long actor, long pack, boolean enabled) {
        lockOwned(actor, pack);
        var settings = enabled
                ? db.one("""
                        UPDATE coc_library_groups SET share_token=COALESCE(share_token,?)
                        WHERE id=? RETURNING is_public,share_token
                        """, UUID.randomUUID(), pack)
                : db.one("""
                        UPDATE coc_library_groups SET share_token=NULL WHERE id=? RETURNING is_public,share_token
                        """, pack);
        if (!enabled) {
            db.update("DELETE FROM coc_library_group_access WHERE group_id=? AND NOT direct_access", pack);
            db.update("UPDATE coc_library_group_access SET link_token=NULL WHERE group_id=? AND link_token IS NOT NULL", pack);
        }
        return sharing(pack, settings);
    }

    @Transactional
    Sharing invite(long actor, long pack, String account) {
        var settings = lockOwned(actor, pack);
        String key = Input.required(account, 254, "邮箱或 QQ 号");
        var users = key.contains("@")
                ? db.rows("SELECT id FROM users WHERE email=? AND NOT banned", Input.email(key))
                : db.rows("SELECT id FROM users WHERE qq_number=? AND NOT banned LIMIT 2", Input.qqNumber(key));
        if (users.size() != 1) throw ApiException.invalid("无法唯一匹配该账号，请核对邮箱或 QQ 号");
        long recipient = (long) users.getFirst().get("id");
        if (recipient == actor) throw ApiException.invalid("请选择其他账号");
        db.update("""
                INSERT INTO coc_library_group_access(group_id,user_id,direct_access) VALUES (?,?,true)
                ON CONFLICT(group_id,user_id) DO UPDATE SET direct_access=true
                """, pack, recipient);
        return sharing(pack, settings);
    }

    @Transactional
    Sharing revoke(long actor, long pack, long recipient) {
        var settings = lockOwned(actor, pack);
        db.update("DELETE FROM coc_library_group_access WHERE group_id=? AND user_id=? AND link_token IS NULL", pack, recipient);
        db.update("UPDATE coc_library_group_access SET direct_access=false WHERE group_id=? AND user_id=?", pack, recipient);
        return sharing(pack, settings);
    }

    @Transactional
    Claimed claim(long actor, UUID token) {
        if (token == null) throw ApiException.missing();
        var group = db.one("""
                SELECT g.id,g.owner_id FROM coc_library_groups g JOIN users u ON u.id=g.owner_id
                WHERE g.share_token=? AND NOT u.banned FOR UPDATE OF g
                """, token);
        long id = (long) group.get("id");
        if ((long) group.get("ownerId") != actor) db.update("""
                INSERT INTO coc_library_group_access(group_id,user_id,link_token) VALUES (?,?,?)
                ON CONFLICT(group_id,user_id) DO UPDATE SET link_token=excluded.link_token
                """, id, actor, token);
        return new Claimed(id);
    }

    private Map<String, Object> lockOwned(long actor, long pack) {
        return db.one("SELECT is_public,share_token FROM coc_library_groups WHERE id=? AND owner_id=? FOR UPDATE", pack, actor);
    }

    private Sharing sharing(long pack, Map<String, Object> settings) {
        var recipients = db.rows("""
                SELECT u.id,u.name FROM coc_library_group_access a JOIN users u ON u.id=a.user_id
                WHERE a.group_id=? AND a.direct_access ORDER BY u.name,u.id
                """, pack).stream().map(row -> new Recipient((long) row.get("id"), (String) row.get("name"))).toList();
        return new Sharing((boolean) settings.get("isPublic"), (UUID) settings.get("shareToken"), recipients);
    }

    private static Pack pack(Map<String, Object> row, long actor, Map<Long, List<CocLibrary.Entry>> entries) {
        long id = (long) row.get("id");
        return new Pack(id, (int) row.get("revision"), (String) row.get("name"), (String) row.get("description"),
                (String) row.get("owner"), (long) row.get("ownerId") == actor, (boolean) row.get("isPublic"),
                (boolean) row.get("shared"), entries.getOrDefault(id, List.of()));
    }
}

@RestController
@RequestMapping("/api/coc-library/packs")
class CocExpansionPacksController {
    private final CocExpansionPacks packs;
    private final RedisState redis;

    CocExpansionPacksController(CocExpansionPacks packs, RedisState redis) {
        this.packs = packs;
        this.redis = redis;
    }

    @GetMapping
    List<CocExpansionPacks.Pack> list(Accounts.Identity actor) { return packs.list(actor.id()); }

    @GetMapping("/{id}/entries/{entry}")
    CocLibrary.Entry entry(Accounts.Identity actor, @PathVariable long id, @PathVariable long entry) {
        return packs.entry(actor.id(), id, entry);
    }

    @PostMapping("/{id}/entries")
    @ResponseStatus(HttpStatus.CREATED)
    CocLibrary.Entry addEntry(Accounts.Identity actor, @PathVariable long id, @RequestParam int revision,
                              @RequestBody CocLibrary.InputEntry input) {
        return packs.addEntry(actor.id(), id, revision, input);
    }

    @GetMapping("/{id}/sharing")
    CocExpansionPacks.Sharing sharing(Accounts.Identity actor, @PathVariable long id) { return packs.sharing(actor.id(), id); }

    @PutMapping("/{id}/sharing")
    CocExpansionPacks.Sharing visibility(Accounts.Identity actor, @PathVariable long id,
                                        @RequestBody CocExpansionPacks.Visibility input) {
        return packs.visibility(actor.id(), id, input.publicPack());
    }

    @PutMapping("/{id}/sharing/link")
    CocExpansionPacks.Sharing link(Accounts.Identity actor, @PathVariable long id, @RequestParam boolean enabled) {
        return packs.link(actor.id(), id, enabled);
    }

    @PostMapping("/{id}/sharing/people")
    CocExpansionPacks.Sharing invite(Accounts.Identity actor, @PathVariable long id, @RequestBody CocExpansionPacks.Invite input) {
        if (redis.rateLimited("coc-pack-invite", Long.toString(actor.id()), 20, 60))
            throw new ApiException(429, "分享操作过于频繁，请稍后重试");
        return packs.invite(actor.id(), id, input.account());
    }

    @DeleteMapping("/{id}/sharing/people/{recipient}")
    CocExpansionPacks.Sharing revoke(Accounts.Identity actor, @PathVariable long id, @PathVariable long recipient) {
        return packs.revoke(actor.id(), id, recipient);
    }

    @PostMapping("/claim")
    CocExpansionPacks.Claimed claim(Accounts.Identity actor, @RequestBody CocExpansionPacks.Claim input) {
        return packs.claim(actor.id(), input.token());
    }
}
