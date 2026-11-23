CREATE TABLE category_role_overrides (
    category_id bigint NOT NULL,
    server_id bigint NOT NULL,
    role_id bigint NOT NULL,
    allow_permissions text[] NOT NULL,
    deny_permissions text[] NOT NULL,
    PRIMARY KEY (category_id, role_id),
    FOREIGN KEY (category_id, server_id) REFERENCES categories(id, server_id) ON DELETE CASCADE,
    FOREIGN KEY (role_id, server_id) REFERENCES server_roles(id, server_id) ON DELETE CASCADE,
    CHECK (NOT (allow_permissions && deny_permissions)),
    CHECK ((allow_permissions || deny_permissions) <@ ARRAY[
        'VIEW_CHANNEL', 'SEND_MESSAGES', 'MANAGE_MESSAGES', 'MANAGE_CHANNELS',
        'MANAGE_PANELS', 'UPLOAD_FILES', 'SEND_BARRAGE', 'MANAGE_BARRAGE'
    ])
);
CREATE INDEX category_overrides_role ON category_role_overrides(role_id, server_id);

CREATE OR REPLACE FUNCTION trpg_channel_role_permissions(target_channel bigint, target_user bigint)
RETURNS text[] LANGUAGE sql STABLE AS $$
    WITH eligible AS (
        SELECT c.id, c.server_id, c.category_id, c.private_channel, m.role
        FROM channels c JOIN members m ON m.server_id=c.server_id
        JOIN users u ON u.id=m.user_id JOIN servers s ON s.id=c.server_id
        WHERE c.id=target_channel AND NOT c.archived AND m.user_id=target_user
          AND NOT u.banned AND NOT s.disabled
    ), roles AS (
        SELECT e.role, e.private_channel, r.permissions,
               g.allow_permissions AS category_allow, g.deny_permissions AS category_deny,
               o.allow_permissions AS channel_allow, o.deny_permissions AS channel_deny
        FROM eligible e JOIN server_roles r ON r.server_id=e.server_id
        LEFT JOIN category_role_overrides g ON g.category_id=e.category_id AND g.role_id=r.id
        LEFT JOIN channel_role_overrides o ON o.channel_id=e.id AND o.role_id=r.id
        WHERE r.builtin_key=e.role OR EXISTS (
            SELECT FROM member_roles a
            WHERE a.server_id=e.server_id AND a.user_id=target_user AND a.role_id=r.id
        )
    ), category_grants AS (
        SELECT unnest(permissions) AS permission FROM roles WHERE role IN ('OWNER','ADMIN') OR NOT private_channel
        UNION
        SELECT unnest(array_remove(permissions,'VIEW_CHANNEL')) FROM roles WHERE role='MEMBER' AND private_channel
        UNION
        SELECT unnest(CASE WHEN role='MEMBER' AND private_channel
            THEN array_remove(category_allow,'VIEW_CHANNEL') ELSE category_allow END)
        FROM roles WHERE role<>'OWNER'
    ), inherited AS (
        SELECT permission FROM category_grants
        EXCEPT
        SELECT unnest(category_deny) FROM roles WHERE role<>'OWNER'
    ), granted AS (
        SELECT permission FROM inherited
        UNION
        SELECT unnest(channel_allow) FROM roles WHERE role<>'OWNER'
    )
    SELECT ARRAY(
        SELECT permission FROM granted
        EXCEPT
        SELECT unnest(channel_deny) FROM roles WHERE role<>'OWNER'
        ORDER BY permission
    );
$$;

CREATE FUNCTION trpg_category_delegable_permissions(target_category bigint, target_user bigint)
RETURNS text[] LANGUAGE sql STABLE AS $$
    WITH channel_grants AS MATERIALIZED (
        SELECT trpg_channel_role_permissions(c.id,target_user) AS grants,
               'VIEW_CHANNEL'=ANY(trpg_channel_permissions(c.id,target_user)) AS visible
        FROM channels c WHERE c.category_id=target_category AND NOT c.archived
    )
    SELECT ARRAY(
        SELECT permission FROM categories g
        CROSS JOIN unnest(trpg_server_permissions(g.server_id,target_user)) AS permission
        WHERE g.id=target_category AND NOT EXISTS (
            SELECT FROM channel_grants scope
            WHERE NOT scope.visible OR NOT ('VIEW_CHANNEL'=ANY(scope.grants)) OR NOT (permission=ANY(scope.grants))
        )
        ORDER BY permission
    );
$$;
