package chat.tabletop;

import static chat.tabletop.Permissions.ALL;
import static chat.tabletop.Permissions.CHANNEL_PERMISSIONS;
import static chat.tabletop.Permissions.MANAGE_MEMBERS;
import static chat.tabletop.Permissions.MANAGE_ROLES;
import static chat.tabletop.Permissions.VIEW_CHANNEL;
import static chat.tabletop.Permissions.canDelegate;
import static chat.tabletop.Permissions.split;
import static chat.tabletop.Permissions.validated;

import chat.tabletop.Permissions.Authority;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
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
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Service
class RoleSettings {
    private static final int MAX_ROLES = 40;

    record Role(long id, String name, String key, boolean builtin, List<String> permissions,
                boolean editable, boolean assignable, boolean overridable) {}
    record RoleInput(String name, List<String> permissions) {}
    record MemberRoles(List<Long> roleIds) {}
    record MemberAssignment(long userId, List<Long> roleIds, boolean manageable, boolean removable) {}
    record ServerRoles(List<Role> roles, List<MemberAssignment> assignments) {}
    record OverrideInput(long roleId, List<String> allow, List<String> deny) {}
    record OverrideUpdate(List<OverrideInput> overrides, List<OverrideInput> expectedPrevious) {}
    record ScopeRoles(List<Role> roles, List<OverrideInput> overrides, List<String> editablePermissions) {}

    enum Scope {
        CHANNEL("channel_role_overrides", "channel_id", "频道"),
        CATEGORY("category_role_overrides", "category_id", "分类");

        private final String table;
        private final String idColumn;
        private final String label;

        Scope(String table, String idColumn, String label) {
            this.table = table;
            this.idColumn = idColumn;
            this.label = label;
        }
    }

    private final Database db;
    private final Permissions permissions;
    private final ApplicationEventPublisher events;

    RoleSettings(Database db, Permissions permissions, ApplicationEventPublisher events) {
        this.db = db;
        this.permissions = permissions;
        this.events = events;
    }

    @Transactional(readOnly = true)
    ServerRoles list(long server, long user) {
        var actor = permissions.server(server, user);
        boolean manageRoles = actor.grants().contains(MANAGE_ROLES);
        boolean manageMembers = actor.grants().contains(MANAGE_MEMBERS);
        if (!manageRoles && !manageMembers) throw ApiException.forbidden();
        var assignments = new HashMap<Long, List<Long>>();
        for (var row : db.rows("SELECT user_id,role_id FROM member_roles WHERE server_id=? ORDER BY role_id", server)) {
            assignments.computeIfAbsent((long) row.get("userId"), ignored -> new ArrayList<>()).add((long) row.get("roleId"));
        }
        var manageableRoles = permissions.manageableRoles(actor);
        var members = db.rows("SELECT user_id,role FROM members WHERE server_id=? ORDER BY user_id", server).stream()
                .map(member -> {
                    long target = (long) member.get("userId");
                    String role = (String) member.get("role");
                    var ids = assignments.getOrDefault(target, List.of());
                    boolean allowed = target != actor.user() && !"OWNER".equals(role)
                            && (actor.owner() || ("MEMBER".equals(role) && manageableRoles.containsAll(ids)));
                    return new MemberAssignment(target, ids, allowed && manageRoles, allowed && manageMembers);
                }).toList();
        return new ServerRoles(roles(actor, manageableRoles), members);
    }

    @Transactional
    Role create(long server, long user, RoleInput input) {
        var actor = permissions.lockServer(server, user);
        actor.require(MANAGE_ROLES);
        permissions.requireRegularServer(server);
        var grants = validated(input.permissions(), ALL);
        if (!canDelegate(actor, grants)) throw ApiException.forbidden();
        long count = (long) db.one("SELECT count(*) AS count FROM server_roles WHERE server_id=? AND builtin_key IS NULL",
                server).get("count");
        if (count >= MAX_ROLES) throw ApiException.invalid("每个服务器最多创建 " + MAX_ROLES + " 个自定义角色");
        long id = (long) db.one("""
                INSERT INTO server_roles(server_id,name,permissions)
                VALUES (?,?,string_to_array(?, ',')) RETURNING id
                """, server, Input.required(input.name(), 40, "角色名称"), String.join(",", grants)).get("id");
        return role(actor, id);
    }

    @Transactional
    Role edit(long server, long user, long roleId, RoleInput input) {
        var actor = permissions.lockServer(server, user);
        actor.require(MANAGE_ROLES);
        permissions.requireRegularServer(server);
        var role = role(actor, roleId);
        var grants = validated(input.permissions(), ALL);
        if (!role.editable() || !canDelegate(actor, grants)) throw ApiException.forbidden();
        String name = role.builtin() ? role.name() : Input.required(input.name(), 40, "角色名称");
        db.update("UPDATE server_roles SET name=?,permissions=string_to_array(?, ',') WHERE id=?",
                name, String.join(",", grants), roleId);
        changed(server);
        return role(actor, roleId);
    }

    @Transactional
    void delete(long server, long user, long roleId) {
        var actor = permissions.lockServer(server, user);
        actor.require(MANAGE_ROLES);
        permissions.requireRegularServer(server);
        var role = role(actor, roleId);
        if (role.builtin() || !role.editable()) throw ApiException.forbidden();
        db.update("DELETE FROM server_roles WHERE id=?", roleId);
        changed(server);
    }

    @Transactional
    void assign(long server, long user, long target, MemberRoles input) {
        var actor = permissions.lockServer(server, user);
        actor.require(MANAGE_ROLES);
        permissions.requireRegularServer(server);
        String baseRole = permissions.memberRole(server, target);
        if (!permissions.canManageMember(actor, target, baseRole)) throw ApiException.forbidden();
        if (input.roleIds() == null || input.roleIds().size() > MAX_ROLES
                || input.roleIds().stream().anyMatch(Objects::isNull)) throw ApiException.invalid("角色列表无效");
        var current = db.rows("SELECT role_id FROM member_roles WHERE server_id=? AND user_id=?", server, target).stream()
                .map(row -> (long) row.get("roleId")).collect(Collectors.toSet());
        var requested = new HashSet<>(input.roleIds());
        var toRemove = new HashSet<>(current);
        toRemove.removeAll(requested);
        var toAdd = new HashSet<>(requested);
        toAdd.removeAll(current);
        if (toAdd.isEmpty() && toRemove.isEmpty()) return;
        var roles = byId(actor);
        for (long id : toRemove) {
            if (!knownRole(roles, id).assignable()) throw ApiException.forbidden();
            db.update("DELETE FROM member_roles WHERE server_id=? AND user_id=? AND role_id=?", server, target, id);
        }
        for (long id : toAdd) {
            if (!knownRole(roles, id).assignable()) throw ApiException.forbidden();
            db.update("INSERT INTO member_roles(server_id,user_id,role_id) VALUES (?,?,?)", server, target, id);
        }
        changed(server);
    }

    @Transactional(readOnly = true)
    ScopeRoles scopeRoles(Scope scope, long id, long user) {
        var actor = scopeActor(scope, id, user, false);
        return scopeRoles(scope, id, actor, scopeGrants(scope, id, actor));
    }

    private Authority scopeActor(Scope scope, long id, long user, boolean lock) {
        Authority actor;
        if (scope == Scope.CATEGORY) {
            long server = (long) db.one("SELECT server_id FROM categories WHERE id=?", id).get("serverId");
            actor = lock ? permissions.lockServer(server, user) : permissions.server(server, user);
            if (lock) db.one("SELECT id FROM categories WHERE id=? AND server_id=?", id, server);
        } else {
            var channel = lock ? permissions.lockChannel(id, user, VIEW_CHANNEL)
                    : permissions.requireChannel(id, user, VIEW_CHANNEL);
            actor = permissions.server((long) channel.get("serverId"), user);
        }
        actor.require(MANAGE_ROLES);
        return actor;
    }

    private List<String> scopeGrants(Scope scope, long id, Authority actor) {
        if (scope == Scope.CATEGORY) return permissions.categoryGrants(actor, id);
        if (actor.owner()) return CHANNEL_PERMISSIONS.stream().sorted().toList();
        return split(db.one("SELECT array_to_string(trpg_channel_permissions(?,?), ',') AS grants",
                id, actor.user()).get("grants"));
    }

    private ScopeRoles scopeRoles(Scope scope, long id, Authority actor, List<String> grants) {
        return new ScopeRoles(roles(actor), overrides(scope, id), grants);
    }

    @Transactional
    ScopeRoles setOverrides(Scope scope, long scopeId, long user, OverrideUpdate input) {
        var actor = scopeActor(scope, scopeId, user, true);
        permissions.requireRegularServer(actor.server());
        var grants = scopeGrants(scope, scopeId, actor);
        if (input.overrides() == null) {
            throw ApiException.invalid("角色覆盖规则无效");
        }
        var roles = byId(actor);
        var current = overrides(scope, scopeId).stream().collect(Collectors.toMap(OverrideInput::roleId, Function.identity()));
        if (input.expectedPrevious() != null) {
            var expected = parseOverrides(input.expectedPrevious());
            if (!current.equals(expected)) throw new ApiException(409, scope.label + "权限已更新，请刷新后重试");
        }
        var requested = parseOverrides(input.overrides());
        for (long id : requested.keySet()) {
            if ("OWNER".equals(knownRole(roles, id).key())) throw ApiException.invalid("不能覆盖服主权限");
        }
        Set<Long> ids = new HashSet<>(current.keySet());
        ids.addAll(requested.keySet());
        boolean updated = false;
        for (long id : ids) {
            var previous = current.get(id);
            var next = requested.get(id);
            if (Objects.equals(previous, next)) continue;
            if (!roles.get(id).overridable() || !canChangeOverride(grants, previous, next)) {
                throw ApiException.forbidden();
            }
            if (next == null) {
                db.update("DELETE FROM " + scope.table + " WHERE " + scope.idColumn + "=? AND role_id=?", scopeId, id);
            } else {
                db.update("""
                        INSERT INTO %s(%s,server_id,role_id,allow_permissions,deny_permissions)
                        VALUES (?,?,?,string_to_array(?, ','),string_to_array(?, ','))
                        ON CONFLICT (%s,role_id) DO UPDATE SET
                          allow_permissions=EXCLUDED.allow_permissions,deny_permissions=EXCLUDED.deny_permissions
                        """.formatted(scope.table, scope.idColumn, scope.idColumn),
                        scopeId, actor.server(), id, String.join(",", next.allow()), String.join(",", next.deny()));
            }
            updated = true;
        }
        if (updated) changed(actor.server());
        return scopeRoles(scope, scopeId, actor, updated ? scopeGrants(scope, scopeId, actor) : grants);
    }

    private Map<Long, OverrideInput> parseOverrides(List<OverrideInput> entries) {
        if (entries.size() > MAX_ROLES + 2) throw ApiException.invalid("角色覆盖规则无效");
        var parsed = new HashMap<Long, OverrideInput>();
        for (var entry : entries) {
            if (entry == null || entry.roleId() <= 0) throw ApiException.invalid("角色覆盖规则无效");
            var allow = validated(entry.allow(), CHANNEL_PERMISSIONS);
            var deny = validated(entry.deny(), CHANNEL_PERMISSIONS);
            if (!Collections.disjoint(allow, deny)
                    || parsed.putIfAbsent(entry.roleId(), new OverrideInput(entry.roleId(), allow, deny)) != null) {
                throw ApiException.invalid("同一角色不能重复或同时允许和拒绝同一权限");
            }
        }
        parsed.values().removeIf(entry -> entry.allow().isEmpty() && entry.deny().isEmpty());
        return parsed;
    }

    private boolean canChangeOverride(List<String> grants, OverrideInput previous, OverrideInput next) {
        var currentAllow = previous == null ? List.of() : previous.allow();
        var currentDeny = previous == null ? List.of() : previous.deny();
        var nextAllow = next == null ? List.of() : next.allow();
        var nextDeny = next == null ? List.of() : next.deny();
        return CHANNEL_PERMISSIONS.stream().filter(grant -> currentAllow.contains(grant) != nextAllow.contains(grant)
                || currentDeny.contains(grant) != nextDeny.contains(grant)).allMatch(grants::contains);
    }

    private List<OverrideInput> overrides(Scope scope, long id) {
        return db.rows("""
                SELECT role_id,array_to_string(allow_permissions, ',') AS allow,
                       array_to_string(deny_permissions, ',') AS deny
                FROM %s WHERE %s=? ORDER BY role_id
                """.formatted(scope.table, scope.idColumn), id).stream().map(row -> new OverrideInput((long) row.get("roleId"),
                split(row.get("allow")), split(row.get("deny")))).toList();
    }

    private List<Role> roles(Authority actor) {
        return roles(actor, permissions.manageableRoles(actor));
    }

    private List<Role> roles(Authority actor, Set<Long> manageableRoles) {
        boolean managesRoles = actor.grants().contains(MANAGE_ROLES);
        return db.rows("""
                SELECT id,name,builtin_key,array_to_string(permissions, ',') AS grants
                FROM server_roles WHERE server_id=?
                ORDER BY CASE builtin_key WHEN 'OWNER' THEN 0 WHEN 'ADMIN' THEN 1 WHEN 'MEMBER' THEN 2 ELSE 3 END,id
                """, actor.server()).stream().map(row -> {
                    long id = (long) row.get("id");
                    String key = (String) row.get("builtinKey");
                    boolean eligible = manageableRoles.contains(id);
                    boolean editable = managesRoles && !"OWNER".equals(key) && (actor.owner() || eligible);
                    boolean assignable = managesRoles && eligible;
                    boolean overridable = managesRoles && !"OWNER".equals(key)
                            && (actor.owner() || eligible || "MEMBER".equals(key));
                    return new Role(id, (String) row.get("name"), key, key != null, split(row.get("grants")),
                            editable, assignable, overridable);
                }).toList();
    }

    private Map<Long, Role> byId(Authority actor) {
        return roles(actor).stream().collect(Collectors.toMap(Role::id, Function.identity()));
    }

    private Role role(Authority actor, long id) {
        return knownRole(byId(actor), id);
    }

    private Role knownRole(Map<Long, Role> roles, long id) {
        var role = roles.get(id);
        if (role == null) throw ApiException.missing();
        return role;
    }

    private void changed(long server) {
        events.publishEvent(new Rooms.AccessChanged(server));
    }
}

@RestController
@RequestMapping("/api")
class RoleSettingsController {
    private final RoleSettings settings;

    RoleSettingsController(RoleSettings settings) {
        this.settings = settings;
    }

    @GetMapping("/servers/{id}/roles")
    RoleSettings.ServerRoles roles(@PathVariable long id, Accounts.Identity actor) {
        return settings.list(id, actor.id());
    }

    @PostMapping("/servers/{id}/roles")
    RoleSettings.Role create(@PathVariable long id, Accounts.Identity actor, @RequestBody RoleSettings.RoleInput input) {
        return settings.create(id, actor.id(), input);
    }

    @PatchMapping("/servers/{id}/roles/{roleId}")
    RoleSettings.Role edit(@PathVariable long id, @PathVariable long roleId, Accounts.Identity actor,
                           @RequestBody RoleSettings.RoleInput input) {
        return settings.edit(id, actor.id(), roleId, input);
    }

    @DeleteMapping("/servers/{id}/roles/{roleId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable long id, @PathVariable long roleId, Accounts.Identity actor) {
        settings.delete(id, actor.id(), roleId);
    }

    @PutMapping("/servers/{id}/members/{userId}/roles")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void assign(@PathVariable long id, @PathVariable long userId, Accounts.Identity actor,
                @RequestBody RoleSettings.MemberRoles input) {
        settings.assign(id, actor.id(), userId, input);
    }

    @GetMapping("/channels/{id}/permissions")
    RoleSettings.ScopeRoles channel(@PathVariable long id, Accounts.Identity actor) {
        return settings.scopeRoles(RoleSettings.Scope.CHANNEL, id, actor.id());
    }

    @PutMapping("/channels/{id}/permissions")
    RoleSettings.ScopeRoles overrides(@PathVariable long id, Accounts.Identity actor,
                                      @RequestBody RoleSettings.OverrideUpdate input) {
        return settings.setOverrides(RoleSettings.Scope.CHANNEL, id, actor.id(), input);
    }

    @GetMapping("/categories/{id}/permissions")
    RoleSettings.ScopeRoles category(@PathVariable long id, Accounts.Identity actor) {
        return settings.scopeRoles(RoleSettings.Scope.CATEGORY, id, actor.id());
    }

    @PutMapping("/categories/{id}/permissions")
    RoleSettings.ScopeRoles categoryOverrides(@PathVariable long id, Accounts.Identity actor,
                                              @RequestBody RoleSettings.OverrideUpdate input) {
        return settings.setOverrides(RoleSettings.Scope.CATEGORY, id, actor.id(), input);
    }
}
