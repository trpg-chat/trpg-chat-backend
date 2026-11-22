ALTER TABLE channels DROP CONSTRAINT channels_kind_check;
ALTER TABLE channels ADD CONSTRAINT channels_kind_check CHECK (kind IN ('TEXT','TABLETOP','TICKET'));

CREATE TABLE campaign_sessions (
    channel_id bigint PRIMARY KEY REFERENCES channels(id) ON DELETE CASCADE,
    host_id bigint REFERENCES users(id),
    audience_allowed boolean NOT NULL DEFAULT true,
    started boolean NOT NULL DEFAULT false,
    legacy_access boolean NOT NULL DEFAULT false
);

CREATE TABLE campaign_admins (
    channel_id bigint NOT NULL,
    server_id bigint NOT NULL,
    user_id bigint NOT NULL,
    PRIMARY KEY (channel_id,user_id),
    FOREIGN KEY (channel_id,server_id) REFERENCES channels(id,server_id) ON DELETE CASCADE,
    FOREIGN KEY (server_id,user_id) REFERENCES members(server_id,user_id) ON DELETE CASCADE
);

CREATE TABLE campaign_participants (
    channel_id bigint NOT NULL,
    server_id bigint NOT NULL,
    user_id bigint NOT NULL,
    status text NOT NULL CHECK (status IN ('PLAYER','APPLIED','INVITED')),
    PRIMARY KEY (channel_id,user_id),
    FOREIGN KEY (channel_id,server_id) REFERENCES channels(id,server_id) ON DELETE CASCADE,
    FOREIGN KEY (server_id,user_id) REFERENCES members(server_id,user_id) ON DELETE CASCADE
);
CREATE INDEX campaign_participant_invitations ON campaign_participants(server_id,user_id) WHERE status='INVITED';

CREATE TABLE campaign_side_messages (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    channel_id bigint NOT NULL REFERENCES channels(id) ON DELETE CASCADE,
    author_id bigint NOT NULL REFERENCES users(id),
    body text NOT NULL CHECK (char_length(body) BETWEEN 1 AND 4000),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX campaign_side_history ON campaign_side_messages(channel_id,id);

CREATE TABLE campaign_announcements (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    channel_id bigint NOT NULL REFERENCES channels(id) ON DELETE CASCADE,
    author_id bigint NOT NULL REFERENCES users(id),
    body text NOT NULL CHECK (char_length(body) BETWEEN 1 AND 4000),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX campaign_announcement_order ON campaign_announcements(channel_id,id);

-- Existing games keep running and retain their prior audience and player access.
INSERT INTO campaign_sessions(channel_id,host_id,audience_allowed,started,legacy_access)
SELECT c.id,s.owner_id,NOT c.private_channel,true,true
FROM channels c JOIN servers s ON s.id=c.server_id WHERE c.kind='TABLETOP';
INSERT INTO campaign_participants(channel_id,server_id,user_id,status)
SELECT c.id,c.server_id,m.user_id,'PLAYER'
FROM channels c JOIN members m ON m.server_id=c.server_id
WHERE c.kind='TABLETOP'
  AND 'VIEW_CHANNEL'=ANY(trpg_channel_permissions(c.id,m.user_id))
  AND 'SEND_MESSAGES'=ANY(trpg_channel_permissions(c.id,m.user_id));

-- Older API replicas also seed safe pending sessions during rolling upgrades.
CREATE FUNCTION trpg_seed_campaign_session() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.kind='TABLETOP' THEN
        INSERT INTO campaign_sessions(channel_id,host_id,audience_allowed)
        SELECT NEW.id,s.owner_id,NOT NEW.private_channel FROM servers s WHERE s.id=NEW.server_id;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER seed_campaign_session AFTER INSERT ON channels
FOR EACH ROW EXECUTE FUNCTION trpg_seed_campaign_session();

-- A departed host must not silently regain campaign authority on rejoining.
CREATE FUNCTION trpg_clear_departed_campaign_host() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE campaign_sessions cs SET host_id=NULL
    FROM channels c WHERE c.id=cs.channel_id AND c.server_id=OLD.server_id AND cs.host_id=OLD.user_id;
    RETURN OLD;
END;
$$;
CREATE TRIGGER clear_departed_campaign_host AFTER DELETE ON members
FOR EACH ROW EXECUTE FUNCTION trpg_clear_departed_campaign_host();

CREATE FUNCTION trpg_channel_role_permissions(target_channel bigint, target_user bigint)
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

CREATE OR REPLACE FUNCTION trpg_channel_permissions(target_channel bigint,target_user bigint)
RETURNS text[] LANGUAGE sql STABLE AS $$
    WITH scope AS (
        SELECT c.kind,c.private_channel,m.role,cs.host_id,cs.audience_allowed,cs.started,cs.legacy_access,
            p.status,ca.user_id IS NOT NULL AS is_admin,
            trpg_channel_role_permissions(c.id,target_user) AS base
        FROM channels c JOIN servers s ON s.id=c.server_id
        JOIN members m ON m.server_id=c.server_id AND m.user_id=target_user
        JOIN users u ON u.id=m.user_id
        LEFT JOIN campaign_sessions cs ON cs.channel_id=c.id
        LEFT JOIN campaign_participants p ON p.channel_id=c.id AND p.user_id=target_user
        LEFT JOIN campaign_admins ca ON ca.channel_id=c.id AND ca.user_id=target_user
        WHERE c.id=target_channel AND NOT c.archived AND NOT s.disabled AND NOT u.banned
    ), access AS (
        SELECT *, (role='OWNER' OR host_id=target_user OR is_admin) IS TRUE AS manager,
            (role='OWNER' OR host_id=target_user OR is_admin OR status='PLAYER') IS TRUE AS participant
        FROM scope
    ), grants AS (
        SELECT unnest(CASE
            WHEN kind='TICKET' THEN array_remove(base,'SEND_MESSAGES')
            WHEN kind<>'TABLETOP' THEN base
            WHEN NOT participant AND NOT (
                (COALESCE(audience_allowed,false) OR COALESCE(legacy_access,false)) AND 'VIEW_CHANNEL'=ANY(base)
            ) THEN ARRAY[]::text[]
            ELSE array_remove(base,'SEND_MESSAGES') || ARRAY['VIEW_CHANNEL'] ||
                CASE WHEN manager THEN ARRAY['MANAGE_MESSAGES','MANAGE_PANELS','UPLOAD_FILES','MANAGE_BARRAGE']
                     ELSE ARRAY[]::text[] END ||
                CASE WHEN started AND participant AND (manager OR 'SEND_MESSAGES'=ANY(base)) THEN ARRAY['SEND_MESSAGES'] ELSE ARRAY[]::text[] END
        END) AS permission FROM access
    )
    SELECT ARRAY(SELECT DISTINCT permission FROM grants ORDER BY permission);
$$;
