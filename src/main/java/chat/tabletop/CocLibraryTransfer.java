package chat.tabletop;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Service
class CocLibraryTransfer {
    private final Database db;
    private final CocLibrary library;
    private final CocLibraryGroups libraryGroups;
    private final ObjectMapper json;

    CocLibraryTransfer(Database db, CocLibrary library, CocLibraryGroups libraryGroups, ObjectMapper json) {
        this.db = db;
        this.library = library;
        this.libraryGroups = libraryGroups;
        this.json = json;
    }

    record Package(String format, Integer version, List<PackEntry> entries, List<PackGroup> groups) {}
    record PackEntry(String id, String kind, JsonNode data) {}
    record PackGroup(String name, String description, List<String> entryIds) {}
    record ImportInput(Package content, boolean keepNameConflicts) {}
    record Result(List<Decision> entries, List<Decision> groups) {}
    record Decision(String name, String kind, String status) {}
    private record Known(long id, JsonNode data) {}
    private record KnownGroup(String description, List<Long> entryIds) {}

    @Transactional(readOnly = true)
    Result preview(long owner, ImportInput input) { return compare(owner, input, false); }

    @Transactional
    Result importPackage(long owner, ImportInput input) {
        // Serialize imports while allowing foreign-key reference checks for saved shares.
        db.one("SELECT id FROM users WHERE id=? FOR NO KEY UPDATE", owner);
        return compare(owner, input, true);
    }

    private Result compare(long owner, ImportInput input, boolean apply) {
        var content = input.content();
        if (content == null || !"trpg-chat-coc-resources".equals(content.format()) || !Integer.valueOf(1).equals(content.version())
                || content.entries() == null || content.entries().size() > 300 || content.groups() == null || content.groups().size() > 100
                || (content.entries().isEmpty() && content.groups().isEmpty()))
            throw ApiException.invalid("请选择有效的 CoC 资料包，每包最多 300 条资料和 100 个组");

        var known = new HashMap<String, List<Known>>();
        for (var entry : library.list(owner))
            known.computeIfAbsent(nameKey(entry.kind(), entry.data().path("name").asText()), key -> new ArrayList<>())
                    .add(new Known(entry.id(), entry.data()));
        var knownGroups = new HashMap<String, List<KnownGroup>>();
        for (var group : libraryGroups.list(owner))
            knownGroups.computeIfAbsent(normalize(group.name()), key -> new ArrayList<>())
                    .add(new KnownGroup(group.description(), group.entryIds()));
        var ids = new HashSet<String>();
        var resolved = new HashMap<String, Long>();
        var entryResults = new ArrayList<Decision>();
        var groupResults = new ArrayList<Decision>();

        for (var entry : content.entries()) {
            if (entry == null || entry.id() == null || entry.id().isBlank() || entry.id().length() > 100 || !ids.add(entry.id())
                    || !("SPELL".equals(entry.kind()) || "WEAPON".equals(entry.kind()) || "ITEM".equals(entry.kind())))
                throw ApiException.invalid("资料包条目的标识或类型无效");
            var payload = new CocLibrary.InputEntry(entry.kind(), entry.data(), null);
            JsonNode data = verifiedData(payload);
            String name = data.path("name").asText();
            var sameName = known.computeIfAbsent(nameKey(entry.kind(), name), key -> new ArrayList<>());
            var exact = sameName.stream().filter(item -> item.data().equals(data)).findFirst();
            String status;
            if (exact.isPresent()) {
                resolved.put(entry.id(), exact.get().id());
                status = "REUSE";
            } else if (!sameName.isEmpty() && !input.keepNameConflicts()) {
                status = "CONFLICT_SKIPPED";
            } else {
                long libraryId = apply ? library.create(owner, payload).id() : -(entryResults.size() + 1L);
                resolved.put(entry.id(), libraryId);
                status = sameName.isEmpty() ? "NEW" : "CONFLICT_COPIED";
                sameName.add(new Known(libraryId, data));
            }
            entryResults.add(new Decision(name, entry.kind(), status));
        }

        for (var group : content.groups()) {
            if (group == null || group.entryIds() == null || group.entryIds().size() > CocLibraryGroups.MAX_ENTRIES
                    || !ids.containsAll(group.entryIds()) || new HashSet<>(group.entryIds()).size() != group.entryIds().size())
                throw ApiException.invalid("资料包里有无效的分组引用");
            String name = CocLibraryGroups.groupName(group.name());
            String description = CocLibraryGroups.groupDescription(group.description());
            var sameName = knownGroups.computeIfAbsent(normalize(name), key -> new ArrayList<>());
            var resolvedIds = new LinkedHashSet<Long>();
            group.entryIds().forEach(id -> resolvedIds.add(resolved.get(id)));
            String status;
            if (resolvedIds.contains(null)) status = "INCOMPLETE_SKIPPED";
            else {
                var groupIds = List.copyOf(resolvedIds);
                var matching = new KnownGroup(description, groupIds);
                if (sameName.contains(matching)) status = "REUSE";
                else if (!sameName.isEmpty() && !input.keepNameConflicts()) status = "CONFLICT_SKIPPED";
                else {
                    if (apply) libraryGroups.save(owner, null, new CocLibraryGroups.GroupInput(name, description, groupIds, null));
                    status = sameName.isEmpty() ? "NEW" : "CONFLICT_COPIED";
                    sameName.add(matching);
                }
            }
            groupResults.add(new Decision(name, "GROUP", status));
        }
        return new Result(entryResults, groupResults);
    }

    private JsonNode verifiedData(CocLibrary.InputEntry entry) {
        try {
            return json.readTree(library.validatedData(entry));
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new IllegalStateException("Invalid validated CoC resource", error);
        }
    }

    private static String nameKey(String kind, String name) { return kind + "/" + normalize(name); }
    private static String normalize(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT);
    }
}

@RestController
@RequestMapping("/api/coc-library/transfer")
class CocLibraryTransferController {
    private final CocLibraryTransfer transfer;

    CocLibraryTransferController(CocLibraryTransfer transfer) { this.transfer = transfer; }

    @PostMapping("/preview")
    CocLibraryTransfer.Result preview(Accounts.Identity actor, @RequestBody CocLibraryTransfer.ImportInput input) {
        return transfer.preview(actor.id(), input);
    }

    @PostMapping("/import")
    CocLibraryTransfer.Result importPackage(Accounts.Identity actor, @RequestBody CocLibraryTransfer.ImportInput input) {
        return transfer.importPackage(actor.id(), input);
    }
}
