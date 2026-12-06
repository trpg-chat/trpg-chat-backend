package chat.tabletop;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Service
class CampaignCharacterBindings {
    record Selection(Long characterId, Integer revision, String reason, Long expectedCharacterId, Integer expectedRevision) {}
    record Locks(Boolean characterLocked, Boolean versionLocked) {}
    record Decision(Boolean approve) {}
    record State(boolean canReview, boolean canBind, List<Map<String,Object>> bindings, List<Map<String,Object>> requests) {}

    private static final String ELIGIBLE = """
            SELECT ch.id AS channel_id,m.user_id
            FROM members m JOIN channels ch ON ch.server_id=m.server_id
            JOIN users u ON u.id=m.user_id AND NOT u.banned
            JOIN campaign_sessions cs ON cs.channel_id=ch.id
            WHERE (cs.host_id=m.user_id OR m.role='OWNER'
              OR EXISTS(SELECT FROM campaign_admins a WHERE a.channel_id=ch.id AND a.user_id=m.user_id)
              OR EXISTS(SELECT FROM campaign_participants p WHERE p.channel_id=ch.id AND p.user_id=m.user_id AND p.status='PLAYER'))
            """;
    private static final String SHARED_OPTION = """
            (EXISTS(SELECT FROM campaign_character_bindings b WHERE b.channel_id=? AND b.user_id=c.owner_id
                      AND b.character_id=r.character_id AND b.revision=r.revision)
             OR EXISTS(SELECT FROM campaign_character_changes h WHERE h.channel_id=? AND h.user_id=c.owner_id AND
                  ((h.character_id=r.character_id AND h.revision=r.revision) OR
                   (h.from_character_id=r.character_id AND h.from_revision=r.revision))))
            """;

    private final Database db;
    private final Campaigns campaigns;
    private final ApplicationEventPublisher events;
    private final ObjectMapper json;

    CampaignCharacterBindings(Database db, Campaigns campaigns, ApplicationEventPublisher events, ObjectMapper json) {
        this.db=db; this.campaigns=campaigns; this.events=events; this.json=json;
    }

    private static boolean host(Map<String,Object> scope, long actor) {
        return Long.valueOf(actor).equals(scope.get("hostId"));
    }

    private boolean eligible(long channel, long user) {
        return db.find(ELIGIBLE + " AND ch.id=? AND m.user_id=?", channel, user).isPresent();
    }

    @Transactional(readOnly=true)
    State state(long channel, long actor) {
        return read(channel, actor, campaigns.scope(channel, actor, false, true));
    }

    private State read(long channel, long actor, Map<String,Object> scope) {
        boolean host=host(scope, actor);
        var bindings=db.rows("""
                SELECT b.user_id,u.name AS user_name,b.character_id,r.name,b.system,b.revision,
                       b.character_locked,b.version_locked,
                       CASE WHEN b.user_id=? THEN r.sheet_data::text END AS data
                FROM campaign_character_bindings b JOIN users u ON u.id=b.user_id
                JOIN character_sheet_revisions r ON r.character_id=b.character_id AND r.revision=b.revision
                JOIN (
                """ + ELIGIBLE + """
                ) e ON e.channel_id=b.channel_id AND e.user_id=b.user_id
                WHERE b.channel_id=? AND b.system=? ORDER BY u.name,u.id
                """,
                actor,channel,scope.get("ruleSystem"));
        for (var row : bindings) {
            var data=(String)row.remove("data");
            try { if (data!=null) row.put("data",json.readTree(data)); }
            catch (JsonProcessingException error) { throw new IllegalStateException(error); }
        }
        var requests=db.rows("""
                SELECT h.id,h.user_id,u.name AS user_name,h.system,h.kind,h.status,h.reason,
                       h.from_character_id,h.from_revision,f.name AS from_name,h.character_id,h.revision,t.name,
                       h.created_at,h.decided_at
                FROM campaign_character_changes h JOIN users u ON u.id=h.user_id
                JOIN character_sheet_revisions f ON f.character_id=h.from_character_id AND f.revision=h.from_revision
                JOIN character_sheet_revisions t ON t.character_id=h.character_id AND t.revision=h.revision
                WHERE h.channel_id=? AND (? OR h.user_id=?) ORDER BY (h.status='PENDING') DESC,h.id DESC
                """, channel,host,actor);
        return new State(host,eligible(channel,actor),bindings,requests);
    }

    @Transactional(readOnly=true)
    List<Map<String,Object>> options(long channel, long actor, long user) {
        var scope=campaigns.scope(channel,actor,false,true);
        authorizeTarget(channel,actor,user,scope);
        String query="""
                SELECT r.character_id,r.name,c.system_key AS system,r.revision
                FROM character_sheet_revisions r JOIN character_sheets c ON c.id=r.character_id
                WHERE c.owner_id=? AND c.system_key=?
                """;
        String order=" ORDER BY c.id,r.revision DESC";
        return user==actor ? db.rows(query+order,user,scope.get("ruleSystem"))
                : db.rows(query+" AND "+SHARED_OPTION+order,user,scope.get("ruleSystem"),channel,channel);
    }

    private void authorizeTarget(long channel, long actor, long user, Map<String,Object> scope) {
        if ((actor!=user && !host(scope,actor)) || !eligible(channel,user)) throw ApiException.forbidden();
    }

    @Transactional
    State choose(long channel, long actor, long user, boolean direct, Selection input) {
        var scope=campaigns.scope(channel,actor,true,true);
        if (direct && !host(scope,actor)) throw ApiException.forbidden();
        authorizeTarget(channel,actor,user,scope);
        if (input.characterId()==null || input.revision()==null || input.characterId()<=0 || input.revision()<=0)
            throw ApiException.invalid("请选择角色及其卡面版本");
        var system=scope.get("ruleSystem");
        if (system==null) throw ApiException.invalid("请先指定跑团规则");
        String valid="""
                SELECT r.character_id FROM character_sheet_revisions r JOIN character_sheets c ON c.id=r.character_id
                WHERE c.owner_id=? AND c.system_key=? AND r.character_id=? AND r.revision=?
                """;
        var option=user==actor ? db.find(valid,user,system,input.characterId(),input.revision())
                : db.find(valid+" AND "+SHARED_OPTION,user,system,input.characterId(),input.revision(),channel,channel);
        if (option.isEmpty()) throw ApiException.invalid("该角色卡版本未提交到本团或不符合当前规则");
        var current=db.find("""
                SELECT character_id,revision,character_locked,version_locked FROM campaign_character_bindings
                WHERE channel_id=? AND user_id=? AND system=?
                """,channel,user,system);
        if (input.expectedCharacterId()!=null || input.expectedRevision()!=null) {
            if (input.expectedCharacterId()==null || input.expectedRevision()==null)
                throw ApiException.invalid("请提供原角色及其卡面版本");
            long source=current.map(row -> (Long) row.get("characterId")).orElse(0L);
            int version=current.map(row -> (Integer) row.get("revision")).orElse(0);
            if (input.expectedCharacterId()!=source || input.expectedRevision()!=version)
                throw new ApiException(409,"出场角色或版本已变化，请刷新后重试");
        }
        if (current.isEmpty()) {
            db.update("""
                    INSERT INTO campaign_character_bindings(channel_id,user_id,server_id,system,character_id,revision)
                    VALUES (?,?,?,?,?,?)
                    """,channel,user,scope.get("serverId"),system,input.characterId(),input.revision());
            syncActive(db,channel,user,input.characterId());
        } else {
            var from=current.get();
            boolean sameCard=input.characterId().equals(from.get("characterId"));
            if (sameCard && input.revision().equals(from.get("revision"))) return read(channel,actor,scope);
            if (direct) {
                if (Boolean.TRUE.equals(from.get(sameCard ? "versionLocked" : "characterLocked")))
                    throw ApiException.invalid("此项已锁定，请先解锁或审核玩家的变更申请");
                apply(channel,user,system,input.characterId(),input.revision());
            } else {
                String reason=Input.required(input.reason(),240,"申请原因");
                String kind=sameCard ? "VERSION" : "CHARACTER";
                var pending=db.find("""
                        SELECT character_id,revision,reason FROM campaign_character_changes
                        WHERE channel_id=? AND user_id=? AND system=? AND kind=? AND status='PENDING'
                        """,channel,user,system,kind);
                if (pending.isPresent()) {
                    var row=pending.get();
                    if (input.characterId().equals(row.get("characterId")) && input.revision().equals(row.get("revision")) && reason.equals(row.get("reason")))
                        return read(channel,actor,scope);
                    throw new ApiException(409,"同类申请正在等待主持审核");
                }
                db.update("""
                        INSERT INTO campaign_character_changes(channel_id,user_id,system,kind,from_character_id,from_revision,character_id,revision,reason)
                        VALUES (?,?,?,?,?,?,?,?,?)
                        """,channel,user,system,kind,from.get("characterId"),from.get("revision"),input.characterId(),input.revision(),reason);
            }
        }
        return changed(channel,actor,scope);
    }

    @Transactional
    State lock(long channel, long actor, long user, Locks input) {
        var scope=campaigns.scope(channel,actor,true,true);
        if (!host(scope,actor) || !eligible(channel,user)) throw ApiException.forbidden();
        if (input.characterLocked()==null && input.versionLocked()==null) throw ApiException.invalid("请选择要更新的锁定项");
        if (db.update("""
                UPDATE campaign_character_bindings SET character_locked=COALESCE(?,character_locked),version_locked=COALESCE(?,version_locked)
                WHERE channel_id=? AND user_id=? AND system=?
                """,input.characterLocked(),input.versionLocked(),channel,user,scope.get("ruleSystem"))==0) throw ApiException.missing();
        return changed(channel,actor,scope);
    }

    @Transactional
    State decide(long channel,long actor,long id,Decision input) {
        var scope=campaigns.scope(channel,actor,true,true);
        if (!host(scope,actor)) throw ApiException.forbidden();
        if (input.approve()==null) throw ApiException.invalid("请选择审核结果");
        var h=db.one("""
                SELECT h.*,b.character_id AS current_character,b.revision AS current_revision FROM campaign_character_changes h
                JOIN campaign_character_bindings b USING (channel_id,user_id,system) WHERE h.channel_id=? AND h.id=?
                """,channel,id);
        if (!"PENDING".equals(h.get("status"))) throw new ApiException(409,"这项申请已处理，请刷新");
        long user=(long)h.get("userId");
        boolean valid=eligible(channel,user) && Objects.equals(scope.get("ruleSystem"),h.get("system"))
                && Objects.equals(h.get("currentCharacter"),h.get("fromCharacterId"))
                && ("CHARACTER".equals(h.get("kind")) || Objects.equals(h.get("currentRevision"),h.get("fromRevision")));
        db.update("UPDATE campaign_character_changes SET status=?,decided_at=clock_timestamp() WHERE id=?",
                !valid ? "SUPERSEDED" : input.approve() ? "APPROVED" : "REJECTED",id);
        if (valid && input.approve()) apply(channel,user,h.get("system"),(long)h.get("characterId"),(int)h.get("revision"));
        return changed(channel,actor,scope);
    }

    private void apply(long channel,long user,Object system,long character,int revision) {
        db.update("""
                UPDATE campaign_character_bindings SET character_id=?,revision=? WHERE channel_id=? AND user_id=? AND system=?
                """,character,revision,channel,user,system);
        db.update("""
                UPDATE campaign_character_changes SET status='SUPERSEDED',decided_at=clock_timestamp()
                WHERE channel_id=? AND user_id=? AND system=? AND status='PENDING'
                  AND (from_character_id<>? OR (kind='VERSION' AND from_revision<>?))
                """,channel,user,system,character,revision);
        syncActive(db,channel,user,character);
    }

    // Only an existing session state can become active; saving the first state activates it later.
    static void syncActive(Database db,long channel,long user,long character) {
        String active="""
                FROM campaign_play_sessions s WHERE s.id=p.session_id AND s.channel_id=p.channel_id
                 AND s.ended_at IS NULL AND p.channel_id=? AND p.owner_id=?
                """;
        db.update("UPDATE campaign_play_characters p SET active_for_checks=false "+active+" AND p.active_for_checks AND p.character_id<>?",channel,user,character);
        db.update("UPDATE campaign_play_characters p SET active_for_checks=true "+active+" AND NOT p.active_for_checks AND p.character_id=?",channel,user,character);
    }

    private State changed(long channel,long actor,Map<String,Object> scope) {
        events.publishEvent(new Tabletop.Changed(channel));
        return read(channel,actor,scope);
    }
}

@RestController
@RequestMapping("/api/channels/{channel}/campaign/character-bindings")
class CampaignCharacterBindingsController {
    private final CampaignCharacterBindings bindings;
    CampaignCharacterBindingsController(CampaignCharacterBindings bindings) { this.bindings=bindings; }

    @GetMapping
    CampaignCharacterBindings.State state(Accounts.Identity actor,@PathVariable long channel) { return bindings.state(channel,actor.id()); }

    @GetMapping("/{user}/options")
    List<Map<String,Object>> options(Accounts.Identity actor,@PathVariable long channel,@PathVariable long user) {
        return bindings.options(channel,actor.id(),user);
    }

    @PutMapping("/me")
    CampaignCharacterBindings.State choose(Accounts.Identity actor,@PathVariable long channel,@RequestBody CampaignCharacterBindings.Selection input) {
        return bindings.choose(channel,actor.id(),actor.id(),false,input);
    }

    @PutMapping("/{user}")
    CampaignCharacterBindings.State assign(Accounts.Identity actor,@PathVariable long channel,@PathVariable long user,@RequestBody CampaignCharacterBindings.Selection input) {
        return bindings.choose(channel,actor.id(),user,true,input);
    }

    @PatchMapping("/{user}/locks")
    CampaignCharacterBindings.State lock(Accounts.Identity actor,@PathVariable long channel,@PathVariable long user,@RequestBody CampaignCharacterBindings.Locks input) {
        return bindings.lock(channel,actor.id(),user,input);
    }

    @PostMapping("/requests/{id}")
    CampaignCharacterBindings.State decide(Accounts.Identity actor,@PathVariable long channel,@PathVariable long id,@RequestBody CampaignCharacterBindings.Decision input) {
        return bindings.decide(channel,actor.id(),id,input);
    }
}
