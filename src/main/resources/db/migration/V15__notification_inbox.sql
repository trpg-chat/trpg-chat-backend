CREATE SEQUENCE campaign_invitation_notice_id;

ALTER TABLE campaign_participants ADD COLUMN invitation_notice_id bigint, ADD COLUMN invited_at timestamptz;

UPDATE campaign_participants
SET invitation_notice_id=nextval('campaign_invitation_notice_id'), invited_at=statement_timestamp()
WHERE status='INVITED';

CREATE FUNCTION trpg_assign_invitation_notice() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.status='INVITED' AND NEW.invitation_notice_id IS NULL THEN
        NEW.invitation_notice_id := nextval('campaign_invitation_notice_id');
        NEW.invited_at := statement_timestamp();
    ELSIF NEW.status<>'INVITED' THEN
        NEW.invitation_notice_id := NULL;
        NEW.invited_at := NULL;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER campaign_invitation_notice
BEFORE INSERT OR UPDATE OF status ON campaign_participants
FOR EACH ROW EXECUTE FUNCTION trpg_assign_invitation_notice();

CREATE INDEX campaign_invitations_by_user ON campaign_participants(user_id, invited_at DESC) WHERE status='INVITED';

CREATE TABLE notification_reads (
    user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    kind text NOT NULL CHECK (kind IN ('INVITATION','ANNOUNCEMENT')),
    source_id bigint NOT NULL,
    PRIMARY KEY (user_id,kind,source_id)
);

CREATE VIEW notification_inbox AS
SELECT p.user_id, 'INVITATION'::text AS kind, p.invitation_notice_id AS source_id,
       p.invited_at AS occurred_at, c.name AS title, s.name AS body, s.id AS server_id, c.id AS channel_id
FROM campaign_participants p JOIN channels c ON c.id=p.channel_id JOIN servers s ON s.id=p.server_id
WHERE p.status='INVITED' AND NOT c.archived AND NOT s.disabled
UNION ALL
SELECT NULL::bigint, 'ANNOUNCEMENT'::text, a.id, a.published_at, a.title, a.body, NULL::bigint, NULL::bigint
FROM (
    SELECT id,published_at,title,body FROM platform_announcements
    WHERE withdrawn_at IS NULL AND expires_at>now()
    ORDER BY id DESC LIMIT 20
) a;
