ALTER TABLE channels
    ADD COLUMN kind text NOT NULL DEFAULT 'TEXT' CHECK (kind IN ('TEXT', 'TABLETOP')),
    ADD UNIQUE (id, server_id);

CREATE TABLE server_roles (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    server_id bigint NOT NULL REFERENCES servers(id) ON DELETE CASCADE,
    name text NOT NULL CHECK (char_length(name) BETWEEN 1 AND 40),
    builtin_key text CHECK (builtin_key IN ('OWNER', 'ADMIN', 'MEMBER')),
    permissions text[] NOT NULL CHECK (permissions <@ ARRAY[
        'VIEW_CHANNEL', 'SEND_MESSAGES', 'MANAGE_MESSAGES', 'MANAGE_CHANNELS',
        'MANAGE_SERVER', 'MANAGE_ROLES', 'MANAGE_MEMBERS', 'MANAGE_INVITES',
        'MANAGE_PANELS', 'UPLOAD_FILES', 'SEND_BARRAGE', 'MANAGE_BARRAGE'
    ]),
    UNIQUE (id, server_id),
    UNIQUE (server_id, builtin_key)
);
CREATE UNIQUE INDEX server_role_names ON server_roles(server_id, lower(name));

CREATE TABLE member_roles (
    server_id bigint NOT NULL,
    user_id bigint NOT NULL,
    role_id bigint NOT NULL,
    PRIMARY KEY (server_id, user_id, role_id),
    FOREIGN KEY (server_id, user_id) REFERENCES members(server_id, user_id) ON DELETE CASCADE,
    FOREIGN KEY (role_id, server_id) REFERENCES server_roles(id, server_id) ON DELETE CASCADE
);
CREATE INDEX member_roles_role ON member_roles(role_id, server_id);

CREATE TABLE channel_role_overrides (
    channel_id bigint NOT NULL,
    server_id bigint NOT NULL,
    role_id bigint NOT NULL,
    allow_permissions text[] NOT NULL,
    deny_permissions text[] NOT NULL,
    PRIMARY KEY (channel_id, role_id),
    FOREIGN KEY (channel_id, server_id) REFERENCES channels(id, server_id) ON DELETE CASCADE,
    FOREIGN KEY (role_id, server_id) REFERENCES server_roles(id, server_id) ON DELETE CASCADE,
    CHECK (NOT (allow_permissions && deny_permissions)),
    CHECK ((allow_permissions || deny_permissions) <@ ARRAY[
        'VIEW_CHANNEL', 'SEND_MESSAGES', 'MANAGE_MESSAGES', 'MANAGE_CHANNELS',
        'MANAGE_PANELS', 'UPLOAD_FILES', 'SEND_BARRAGE', 'MANAGE_BARRAGE'
    ])
);
CREATE INDEX channel_overrides_role ON channel_role_overrides(role_id, server_id);

CREATE FUNCTION trpg_builtin_roles()
RETURNS TABLE (role_key text, role_name text, grants text[]) LANGUAGE sql IMMUTABLE AS $$
    VALUES ('OWNER', '服主', ARRAY[
        'VIEW_CHANNEL', 'SEND_MESSAGES', 'MANAGE_MESSAGES', 'MANAGE_CHANNELS',
        'MANAGE_SERVER', 'MANAGE_ROLES', 'MANAGE_MEMBERS', 'MANAGE_INVITES',
        'MANAGE_PANELS', 'UPLOAD_FILES', 'SEND_BARRAGE', 'MANAGE_BARRAGE'
    ]), ('ADMIN', '管理员', ARRAY[
        'VIEW_CHANNEL', 'SEND_MESSAGES', 'MANAGE_MESSAGES', 'MANAGE_CHANNELS',
        'MANAGE_SERVER', 'MANAGE_ROLES', 'MANAGE_MEMBERS', 'MANAGE_INVITES',
        'MANAGE_PANELS', 'UPLOAD_FILES', 'SEND_BARRAGE', 'MANAGE_BARRAGE'
    ]), ('MEMBER', '成员', ARRAY['VIEW_CHANNEL', 'SEND_MESSAGES', 'SEND_BARRAGE']);
$$;

INSERT INTO server_roles(server_id, name, builtin_key, permissions)
SELECT s.id, role_name, role_key, grants FROM servers s CROSS JOIN trpg_builtin_roles();

-- Seed roles on inserts from both old and new API replicas during a rolling upgrade.
CREATE FUNCTION trpg_seed_server_roles() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO server_roles(server_id, name, builtin_key, permissions)
    SELECT NEW.id, role_name, role_key, grants FROM trpg_builtin_roles();
    RETURN NEW;
END;
$$;

CREATE TRIGGER seed_server_roles AFTER INSERT ON servers
FOR EACH ROW EXECUTE FUNCTION trpg_seed_server_roles();

CREATE FUNCTION trpg_server_permissions(target_server bigint, target_user bigint)
RETURNS text[] LANGUAGE sql STABLE AS $$
    SELECT ARRAY(
        SELECT DISTINCT permission
        FROM members m JOIN users u ON u.id=m.user_id JOIN servers s ON s.id=m.server_id
        JOIN server_roles r ON r.server_id=m.server_id
        CROSS JOIN unnest(r.permissions) AS permission
        WHERE m.server_id=target_server AND m.user_id=target_user AND NOT u.banned AND NOT s.disabled
          AND (r.builtin_key=m.role OR EXISTS (
              SELECT FROM member_roles a
              WHERE a.server_id=m.server_id AND a.user_id=m.user_id AND a.role_id=r.id
          ))
        ORDER BY permission
    );
$$;

CREATE FUNCTION trpg_channel_permissions(target_channel bigint, target_user bigint)
RETURNS text[] LANGUAGE sql STABLE AS $$
    WITH eligible AS (
        SELECT c.id, c.server_id, c.private_channel, m.role
        FROM channels c JOIN members m ON m.server_id=c.server_id
        JOIN users u ON u.id=m.user_id JOIN servers s ON s.id=c.server_id
        WHERE c.id=target_channel AND NOT c.archived AND m.user_id=target_user
          AND NOT u.banned AND NOT s.disabled
    ), roles AS (
        SELECT e.role, e.private_channel, r.permissions, o.allow_permissions, o.deny_permissions
        FROM eligible e JOIN server_roles r ON r.server_id=e.server_id
        LEFT JOIN channel_role_overrides o ON o.channel_id=e.id AND o.role_id=r.id
        WHERE r.builtin_key=e.role OR EXISTS (
            SELECT FROM member_roles a
            WHERE a.server_id=e.server_id AND a.user_id=target_user AND a.role_id=r.id
        )
    ), granted AS (
        SELECT unnest(permissions) AS permission FROM roles WHERE role IN ('OWNER','ADMIN') OR NOT private_channel
        UNION
        SELECT unnest(array_remove(permissions, 'VIEW_CHANNEL')) AS permission FROM roles
        WHERE role='MEMBER' AND private_channel
        UNION
        SELECT unnest(allow_permissions) AS permission FROM roles WHERE role<>'OWNER'
    ), denied AS (
        SELECT unnest(deny_permissions) AS permission FROM roles WHERE role<>'OWNER'
    )
    SELECT ARRAY(SELECT permission FROM granted EXCEPT SELECT permission FROM denied ORDER BY permission);
$$;
