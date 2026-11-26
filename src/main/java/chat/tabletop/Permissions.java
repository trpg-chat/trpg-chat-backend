package chat.tabletop;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

@Service
class Permissions {
    static final String VIEW_CHANNEL = "VIEW_CHANNEL";
    static final String SEND_MESSAGES = "SEND_MESSAGES";
    static final String MANAGE_MESSAGES = "MANAGE_MESSAGES";
    static final String MANAGE_CHANNELS = "MANAGE_CHANNELS";
    static final String MANAGE_SERVER = "MANAGE_SERVER";
    static final String MANAGE_ROLES = "MANAGE_ROLES";
    static final String MANAGE_MEMBERS = "MANAGE_MEMBERS";
    static final String MANAGE_INVITES = "MANAGE_INVITES";
    static final String MANAGE_PANELS = "MANAGE_PANELS";
    static final String UPLOAD_FILES = "UPLOAD_FILES";
    static final String SEND_BARRAGE = "SEND_BARRAGE";
    static final String MANAGE_BARRAGE = "MANAGE_BARRAGE";

    static final Set<String> CHANNEL_PERMISSIONS = Set.of(VIEW_CHANNEL, SEND_MESSAGES, MANAGE_MESSAGES,
            MANAGE_CHANNELS, MANAGE_PANELS, UPLOAD_FILES, SEND_BARRAGE, MANAGE_BARRAGE);
    static final Set<String> ALL = Set.of(VIEW_CHANNEL, SEND_MESSAGES, MANAGE_MESSAGES, MANAGE_CHANNELS,
            MANAGE_SERVER, MANAGE_ROLES, MANAGE_MEMBERS, MANAGE_INVITES, MANAGE_PANELS, UPLOAD_FILES,
            SEND_BARRAGE, MANAGE_BARRAGE);

    private final Database db;

    Permissions(Database db) {
        this.db = db;
    }

    record Authority(long server, long user, String role, List<String> grants) {
        boolean owner() {
            return "OWNER".equals(role);
        }

        void require(String grant) {
            if (!grants.contains(grant)) throw ApiException.forbidden();
        }
    }

    Authority server(long server, long user) {
        var row = db.one("""
                SELECT m.role,array_to_string(trpg_server_permissions(s.id,u.id), ',') AS grants
                FROM members m JOIN servers s ON s.id=m.server_id JOIN users u ON u.id=m.user_id
                WHERE s.id=? AND u.id=? AND NOT s.disabled AND NOT u.banned
                """, server, user);
        return new Authority(server, user, (String) row.get("role"), split(row.get("grants")));
    }

    Long publicCampaignId(long server) {
        return db.find("SELECT id FROM public_campaigns WHERE server_id=?", server)
                .map(row -> (Long) row.get("id")).orElse(null);
    }

    void requireRegularServer(long server) {
        if (publicCampaignId(server) != null) throw ApiException.forbidden();
    }

    Authority lockServer(long server, long user) {
        lockScope(server, user);
        return server(server, user);
    }

    private void lockScope(long server, long user) {
        db.one("""
                SELECT s.id FROM servers s JOIN members m ON m.server_id=s.id
                WHERE s.id=? AND m.user_id=? AND NOT s.disabled FOR UPDATE OF s
                """, server, user);
        db.one("SELECT id FROM users WHERE id=? AND NOT banned FOR SHARE", user);
    }

    Map<String, Object> requireChannel(long channel, long user, String permission) {
        var row = db.one("""
                SELECT c.id,c.server_id,c.category_id,c.private_channel,c.kind,m.role,
                       array_to_string(access.grants, ',') AS permissions
                FROM channels c JOIN members m ON m.server_id=c.server_id
                CROSS JOIN LATERAL (SELECT trpg_channel_permissions(c.id,m.user_id) AS grants) access
                WHERE c.id=? AND m.user_id=? AND 'VIEW_CHANNEL'=ANY(access.grants)
                """, channel, user);
        var grants = split(row.get("permissions"));
        if (!grants.contains(permission)) throw ApiException.forbidden();
        row.put("permissions", grants);
        return row;
    }

    Map<String, Object> lockChannel(long channel, long user, String permission) {
        var room = requireChannel(channel, user, permission);
        lockScope((long) room.get("serverId"), user);
        return requireChannel(channel, user, permission);
    }

    List<String> categoryGrants(Authority actor, long category) {
        if (actor.owner()) return CHANNEL_PERMISSIONS.stream().sorted().toList();
        return split(db.one("SELECT array_to_string(trpg_category_delegable_permissions(?,?), ',') AS grants",
                category, actor.user()).get("grants"));
    }

    void requireCategoryTransition(Authority actor, Long category, List<String> channelGrants) {
        if (category == null || actor.owner()) return;
        var rules = db.rows("""
                SELECT r.id,r.builtin_key,array_to_string(o.allow_permissions || o.deny_permissions, ',') AS grants
                FROM category_role_overrides o JOIN server_roles r ON r.id=o.role_id WHERE o.category_id=?
                """, category);
        if (rules.isEmpty()) return;
        actor.require(MANAGE_ROLES);
        var managed = manageableRoles(actor);
        var categoryGrants = categoryGrants(actor, category);
        for (var rule : rules) {
            var grants = split(rule.get("grants"));
            if ((!"MEMBER".equals(rule.get("builtinKey")) && !managed.contains((long) rule.get("id")))
                    || !categoryGrants.containsAll(grants) || !channelGrants.containsAll(grants)) {
                throw ApiException.forbidden();
            }
        }
    }

    static List<String> split(Object grants) {
        return grants instanceof String value && !value.isEmpty() ? Arrays.asList(value.split(",")) : List.of();
    }

    static List<String> validated(List<String> grants, Set<String> accepted) {
        if (grants == null || grants.size() > accepted.size()
                || grants.stream().anyMatch(grant -> grant == null || !accepted.contains(grant))) {
            throw ApiException.invalid("无效的权限");
        }
        return grants.stream().distinct().sorted().toList();
    }

    String memberRole(long server, long target) {
        return (String) db.one("SELECT role FROM members WHERE server_id=? AND user_id=?", server, target)
                .get("role");
    }

    boolean canManageMember(Authority actor, long target, String baseRole) {
        if (actor.user() == target || "OWNER".equals(baseRole)) return false;
        if (actor.owner()) return true;
        if (!"MEMBER".equals(baseRole)) return false;
        var currentRoles = db.rows("SELECT role_id FROM member_roles WHERE server_id=? AND user_id=?", actor.server(), target)
                .stream().map(row -> (long) row.get("roleId")).toList();
        return manageableRoles(actor).containsAll(currentRoles);
    }

    Set<Long> manageableRoles(Authority actor) {
        return db.rows("""
                SELECT r.id,array_to_string(r.permissions, ',') AS grants,
                       (? OR (NOT EXISTS (
                         SELECT FROM member_roles a JOIN members m ON m.server_id=a.server_id AND m.user_id=a.user_id
                         WHERE a.role_id=r.id AND m.role IN ('OWNER','ADMIN')
                       ) AND NOT EXISTS (
                         SELECT FROM channel_role_overrides o JOIN channels c ON c.id=o.channel_id
                         CROSS JOIN LATERAL (SELECT trpg_channel_permissions(c.id,?) AS grants) AS scope
                         WHERE o.role_id=r.id AND NOT c.archived
                           AND (NOT ('VIEW_CHANNEL'=ANY(scope.grants))
                             OR NOT ((o.allow_permissions || o.deny_permissions) <@ scope.grants))
                       ) AND NOT EXISTS (
                         SELECT FROM category_role_overrides o WHERE o.role_id=r.id
                           AND NOT ((o.allow_permissions || o.deny_permissions)
                                    <@ trpg_category_delegable_permissions(o.category_id,?))
                       ))) AS controllable
                FROM server_roles r WHERE r.server_id=? AND r.builtin_key IS NULL
                """, actor.owner(), actor.user(), actor.user(), actor.server()).stream()
                .filter(role -> Boolean.TRUE.equals(role.get("controllable")) && canDelegate(actor, split(role.get("grants"))))
                .map(role -> (long) role.get("id")).collect(Collectors.toUnmodifiableSet());
    }

    static boolean canDelegate(Authority actor, List<String> grants) {
        return actor.owner() || (!grants.contains(MANAGE_ROLES) && actor.grants().containsAll(grants));
    }
}
