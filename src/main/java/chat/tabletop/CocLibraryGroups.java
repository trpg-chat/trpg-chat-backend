package chat.tabletop;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@Service
class CocLibraryGroups {
    static final int MAX_ENTRIES = 40;
    private final Database db;

    CocLibraryGroups(Database db) { this.db = db; }

    record Group(long id, int revision, String name, String description, List<Long> entryIds) {}
    record GroupInput(String name, String description, List<Long> entryIds, Integer revision) {}

    @Transactional(readOnly = true)
    List<Group> list(long owner) {
        return db.rows("""
                SELECT g.id,g.revision,g.name,g.description,
                    COALESCE(string_agg(e.entry_id::text, ',' ORDER BY e.position), '') AS entry_ids
                FROM coc_library_groups g
                LEFT JOIN coc_library_group_entries e ON e.group_id=g.id
                WHERE g.owner_id=? GROUP BY g.id ORDER BY g.id
                """, owner).stream().map(CocLibraryGroups::decode).toList();
    }

    @Transactional
    Group save(long owner, Long id, GroupInput input) {
        String name = groupName(input.name());
        String description = groupDescription(input.description());
        var entries = input.entryIds();
        if (entries == null || entries.size() > MAX_ENTRIES || new HashSet<>(entries).size() != entries.size()
                || entries.stream().anyMatch(entry -> entry == null || entry <= 0))
            throw ApiException.invalid("每组最多包含 " + MAX_ENTRIES + " 条不同的法术或武器");
        int revision;
        if (id == null) {
            var group = db.one("""
                    INSERT INTO coc_library_groups(owner_id,name,description) VALUES (?,?,?) RETURNING id,revision
                    """, owner, name, description);
            id = (long) group.get("id");
            revision = (int) group.get("revision");
        } else {
            revision = lock(owner, id, input.revision()) + 1;
            db.update("UPDATE coc_library_groups SET name=?,description=?,revision=? WHERE id=?", name, description, revision, id);
        }
        for (long entry : entries) {
            if (db.find("""
                    SELECT id FROM coc_library_entries WHERE owner_id=? AND id=? AND kind IN ('SPELL','WEAPON') FOR KEY SHARE
                    """, owner, entry).isEmpty())
                throw ApiException.invalid("组内有已删除或不可用的资料，请刷新后重新选择");
        }
        db.update("DELETE FROM coc_library_group_entries WHERE group_id=?", id);
        for (int index = 0; index < entries.size(); index++)
            db.update("INSERT INTO coc_library_group_entries(group_id,entry_id,position) VALUES (?,?,?)", id, entries.get(index), index);
        return new Group(id, revision, name, description, List.copyOf(entries));
    }

    @Transactional
    void delete(long owner, long id, int revision) {
        lock(owner, id, revision);
        db.update("DELETE FROM coc_library_groups WHERE id=?", id);
    }

    private int lock(long owner, long id, Integer expected) {
        int revision = (int) db.one("SELECT revision FROM coc_library_groups WHERE id=? AND owner_id=? FOR UPDATE", id, owner).get("revision");
        if (expected == null || expected != revision) throw new ApiException(409, "资料组已更新，请刷新后重试");
        return revision;
    }

    static String groupName(String name) { return Input.required(name, 100, "资料组名称"); }

    static String groupDescription(String description) {
        String text = description == null ? "" : description.strip();
        if (text.length() > 500 || text.indexOf(0) >= 0) throw ApiException.invalid("资料组说明最多 500 个字符");
        return text;
    }

    private static Group decode(Map<String, Object> row) {
        String ids = (String) row.get("entryIds");
        return new Group((long) row.get("id"), (int) row.get("revision"), (String) row.get("name"),
                (String) row.get("description"), ids.isEmpty() ? List.of() : java.util.Arrays.stream(ids.split(",")).map(Long::valueOf).toList());
    }
}

@RestController
@RequestMapping("/api/coc-library/groups")
class CocLibraryGroupsController {
    private final CocLibraryGroups groups;
    CocLibraryGroupsController(CocLibraryGroups groups) { this.groups = groups; }

    @GetMapping
    List<CocLibraryGroups.Group> list(Accounts.Identity actor) { return groups.list(actor.id()); }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    CocLibraryGroups.Group create(Accounts.Identity actor, @RequestBody CocLibraryGroups.GroupInput input) {
        return groups.save(actor.id(), null, input);
    }

    @PutMapping("/{id}")
    CocLibraryGroups.Group update(Accounts.Identity actor, @PathVariable long id, @RequestBody CocLibraryGroups.GroupInput input) {
        return groups.save(actor.id(), id, input);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(Accounts.Identity actor, @PathVariable long id, @RequestParam int revision) { groups.delete(actor.id(), id, revision); }
}
