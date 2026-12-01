package chat.tabletop;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@Service
class CampaignCocSpells {
    private final Database db;
    private final Campaigns campaigns;
    private final CocLibrary library;

    CampaignCocSpells(Database db, Campaigns campaigns, CocLibrary library) {
        this.db = db;
        this.campaigns = campaigns;
        this.library = library;
    }

    record ShareInput(Boolean toAllPlayers, Long recipientId, JsonNode spell) {}
    record Inbox(List<Map<String, Object>> players, List<Map<String, Object>> shares) {}

    @Transactional(readOnly = true)
    Inbox inbox(long channel, long actor) {
        var room = campaigns.scope(channel, actor, false, true);
        if (!"COC7".equals(room.get("ruleSystem"))) throw ApiException.missing();
        var players = canSend(channel, actor, room) ? players(channel, actor) : List.<Map<String, Object>>of();
        var shares = db.rows("""
                SELECT s.id,s.sender_id,u.name AS sender_name,s.spell::text AS spell,s.to_all_players,s.created_at
                FROM campaign_coc_spell_shares s LEFT JOIN users u ON u.id=s.sender_id
                WHERE s.channel_id=? AND (s.sender_id=? OR EXISTS (
                    SELECT FROM campaign_coc_spell_recipients r WHERE r.share_id=s.id AND r.user_id=?))
                ORDER BY s.id DESC LIMIT 100
                """, channel, actor, actor);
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
        String spell = library.validatedData(new CocLibrary.InputEntry("SPELL", input.spell(), null));
        long share = (long) db.one("""
                INSERT INTO campaign_coc_spell_shares(channel_id,sender_id,spell,to_all_players)
                VALUES (?,?,?::jsonb,?) RETURNING id
                """, channel, actor, spell, input.toAllPlayers()).get("id");
        for (long recipient : recipients)
            db.update("INSERT INTO campaign_coc_spell_recipients(share_id,user_id) VALUES (?,?)", share, recipient);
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
@RequestMapping("/api/channels/{channel}/campaign/coc-spells")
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
}
