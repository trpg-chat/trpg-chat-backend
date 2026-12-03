package chat.tabletop;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Service
class CampaignCocSpells {
    private final Database db;
    private final Campaigns campaigns;
    private final CocLibrary library;
    private final CocLibraryTransfer transfer;
    private final ObjectMapper json;

    CampaignCocSpells(Database db, Campaigns campaigns, CocLibrary library, CocLibraryTransfer transfer, ObjectMapper json) {
        this.db = db;
        this.campaigns = campaigns;
        this.library = library;
        this.transfer = transfer;
        this.json = json;
    }

    record ShareEntry(String kind, JsonNode data) {}
    record Bundle(String name, String description, List<ShareEntry> entries) {}
    record ShareInput(Boolean toAllPlayers, Long recipientId, JsonNode spell, Bundle bundle) {
        ShareInput(Boolean toAllPlayers, Long recipientId, JsonNode spell) {
            this(toAllPlayers, recipientId, spell, null);
        }
    }
    record Inbox(List<Map<String, Object>> players, List<Map<String, Object>> shares) {}
    private static final String VISIBLE = """
            FROM campaign_coc_spell_shares s LEFT JOIN users u ON u.id=s.sender_id
            WHERE s.channel_id=? AND (s.sender_id=? OR EXISTS (
                SELECT FROM campaign_coc_spell_recipients r WHERE r.share_id=s.id AND r.user_id=?))
            """;

    @Transactional(readOnly = true)
    Inbox inbox(long channel, long actor) {
        var room = campaigns.scope(channel, actor, false, true);
        if (!"COC7".equals(room.get("ruleSystem"))) throw ApiException.missing();
        var players = canSend(channel, actor, room) ? players(channel, actor) : List.<Map<String, Object>>of();
        var shares = db.rows("""
                SELECT s.id,s.sender_id,u.name AS sender_name,s.spell::text AS spell,s.bundle::text AS bundle,s.to_all_players,s.created_at,
                    EXISTS (SELECT FROM coc_library_share_imports i WHERE i.share_id=s.id AND i.owner_id=?) AS saved
                """ + VISIBLE + " ORDER BY s.id DESC LIMIT 100", actor, channel, actor, actor);
        return new Inbox(players, shares);
    }

    @Transactional
    void share(long channel, long actor, ShareInput input) {
        var room = campaigns.scope(channel, actor, true, true);
        if (!"COC7".equals(room.get("ruleSystem")) || !canSend(channel, actor, room)) throw ApiException.forbidden();
        if (input.toAllPlayers() == null || input.toAllPlayers() != (input.recipientId() == null))
            throw ApiException.invalid("请选择全体玩家或一名指定玩家");
        var recipients = players(channel, actor).stream().map(player -> (long) player.get("id"))
                .filter(id -> input.recipientId() == null || input.recipientId().equals(id)).toList();
        if (recipients.isEmpty()) throw ApiException.invalid("没有符合条件的接收玩家，请刷新后重试");
        if ((input.spell() == null) == (input.bundle() == null)) throw ApiException.invalid("请选择一条资料或一个资料组");
        Bundle bundle = input.bundle() == null ? null : validatedBundle(input.bundle());
        String spell;
        if (bundle == null) spell = library.validatedData(new CocLibrary.InputEntry("SPELL", input.spell(), null));
        else if (bundle.name() == null && "SPELL".equals(bundle.entries().getFirst().kind()))
            spell = bundle.entries().getFirst().data().toString();
        else {
            String title = bundle.name() == null ? bundle.entries().getFirst().data().path("name").asText() : bundle.name();
            spell = json.createObjectNode().put("name", title).put("effect", "请在支持 CoC 资料分享的聊天端查看完整内容。").toString();
        }
        long share = (long) db.one("""
                INSERT INTO campaign_coc_spell_shares(channel_id,sender_id,spell,to_all_players,bundle)
                VALUES (?,?,?::jsonb,?,?::jsonb) RETURNING id
                """, channel, actor, spell, input.toAllPlayers(), bundle == null ? null : json.valueToTree(bundle).toString()).get("id");
        for (long recipient : recipients)
            db.update("INSERT INTO campaign_coc_spell_recipients(share_id,user_id) VALUES (?,?)", share, recipient);
    }

    @Transactional
    void save(long channel, long actor, long id) {
        var room = campaigns.scope(channel, actor, true, true);
        if (!"COC7".equals(room.get("ruleSystem"))) throw ApiException.missing();
        var row = db.one("SELECT s.spell::text AS spell,s.bundle::text AS bundle " + VISIBLE + " AND s.id=?", channel, actor, actor, id);
        if (db.update("""
                INSERT INTO coc_library_share_imports(owner_id,share_id) VALUES (?,?) ON CONFLICT DO NOTHING
                """, actor, id) == 0) return;
        try {
            String content = (String) row.get("bundle");
            Bundle bundle = content == null ? new Bundle(null, "", List.of(new ShareEntry("SPELL", json.readTree((String) row.get("spell")))))
                    : json.readValue(content, Bundle.class);
            var entries = new ArrayList<CocLibraryTransfer.PackEntry>();
            for (var entry : bundle.entries())
                entries.add(new CocLibraryTransfer.PackEntry(Integer.toString(entries.size()), entry.kind(), entry.data()));
            var groups = bundle.name() == null ? List.<CocLibraryTransfer.PackGroup>of()
                    : List.of(new CocLibraryTransfer.PackGroup(bundle.name(), bundle.description(), entries.stream().map(CocLibraryTransfer.PackEntry::id).toList()));
            transfer.importPackage(actor, new CocLibraryTransfer.ImportInput(
                    new CocLibraryTransfer.Package("trpg-chat-coc-resources", 1, entries, groups), true));
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Invalid saved CoC share", error);
        }
    }

    private Bundle validatedBundle(Bundle bundle) {
        var items = bundle.entries();
        boolean group = bundle.name() != null;
        if (items == null || items.isEmpty() || items.size() > CocLibraryGroups.MAX_ENTRIES || (!group && items.size() != 1))
            throw ApiException.invalid("请选择有效的单条资料或包含 1 至 " + CocLibraryGroups.MAX_ENTRIES + " 条资料的组");
        var validated = new ArrayList<ShareEntry>();
        for (var item : items) {
            if (item == null || !("SPELL".equals(item.kind()) || "WEAPON".equals(item.kind()) || "ITEM".equals(item.kind())))
                throw ApiException.invalid("请选择有效的法术、武器或物品");
            try {
                validated.add(new ShareEntry(item.kind(), json.readTree(library.validatedData(new CocLibrary.InputEntry(item.kind(), item.data(), null)))));
            } catch (JsonProcessingException error) {
                throw new IllegalStateException("Invalid validated CoC share", error);
            }
        }
        return new Bundle(group ? CocLibraryGroups.groupName(bundle.name()) : null,
                group ? CocLibraryGroups.groupDescription(bundle.description()) : "", validated);
    }

    private boolean canSend(long channel, long actor, Map<String, Object> room) {
        return campaigns.canManage(room, actor) || db.find(
                "SELECT 1 FROM campaign_participants WHERE channel_id=? AND user_id=? AND status='PLAYER'", channel, actor).isPresent();
    }

    private List<Map<String, Object>> players(long channel, long actor) {
        return db.rows("""
                SELECT u.id,u.name FROM campaign_participants p JOIN users u ON u.id=p.user_id
                JOIN campaign_sessions cs ON cs.channel_id=p.channel_id
                WHERE p.channel_id=? AND p.status='PLAYER' AND u.id<>? AND u.id IS DISTINCT FROM cs.host_id AND NOT u.banned
                    AND 'VIEW_CHANNEL'=ANY(trpg_channel_permissions(p.channel_id,u.id))
                ORDER BY u.name,u.id
                """, channel, actor);
    }
}

@RestController
@RequestMapping({"/api/channels/{channel}/campaign/coc-spells", "/api/channels/{channel}/campaign/coc-resources"})
class CampaignCocSpellsController {
    private final CampaignCocSpells spells;
    private final RedisState redis;

    CampaignCocSpellsController(CampaignCocSpells spells, RedisState redis) {
        this.spells = spells;
        this.redis = redis;
    }

    @GetMapping
    CampaignCocSpells.Inbox inbox(Accounts.Identity actor, @PathVariable long channel) {
        return spells.inbox(channel, actor.id());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void share(Accounts.Identity actor, @PathVariable long channel, @RequestBody CampaignCocSpells.ShareInput input) {
        redis.limit("campaign-coc-spells", Long.toString(actor.id()), 30, 60);
        spells.share(channel, actor.id(), input);
    }

    @PostMapping("/{id}/save")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void save(Accounts.Identity actor, @PathVariable long channel, @PathVariable long id) {
        redis.limit("campaign-coc-resource-import", Long.toString(actor.id()), 30, 60);
        spells.save(channel, actor.id(), id);
    }
}
