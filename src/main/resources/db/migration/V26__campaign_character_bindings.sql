-- Record the first available revision for existing sheets. Earlier edits were not retained.
CREATE TABLE character_sheet_revisions (
    character_id bigint NOT NULL REFERENCES character_sheets(id) ON DELETE CASCADE,
    revision integer NOT NULL,
    name text NOT NULL,
    sheet_data jsonb NOT NULL,
    PRIMARY KEY (character_id,revision)
);
INSERT INTO character_sheet_revisions
SELECT id,revision,name,sheet_data FROM character_sheets WHERE system_key IN ('COC7','DND2024');

CREATE FUNCTION trpg_record_character_revision() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO character_sheet_revisions VALUES (NEW.id,NEW.revision,NEW.name,NEW.sheet_data)
    ON CONFLICT DO NOTHING;
    RETURN NEW;
END;
$$;
CREATE TRIGGER record_character_revision AFTER INSERT OR UPDATE OF revision ON character_sheets
FOR EACH ROW WHEN (NEW.system_key IN ('COC7','DND2024')) EXECUTE FUNCTION trpg_record_character_revision();

CREATE TABLE campaign_character_bindings (
    channel_id bigint NOT NULL REFERENCES campaign_sessions(channel_id) ON DELETE CASCADE,
    user_id bigint NOT NULL,
    server_id bigint NOT NULL,
    system text NOT NULL CHECK (system IN ('COC7','DND2024')),
    character_id bigint NOT NULL,
    revision integer NOT NULL,
    character_locked boolean NOT NULL DEFAULT false,
    version_locked boolean NOT NULL DEFAULT false,
    PRIMARY KEY (channel_id,user_id,system),
    FOREIGN KEY (channel_id,server_id) REFERENCES channels(id,server_id) ON DELETE CASCADE,
    FOREIGN KEY (server_id,user_id) REFERENCES members(server_id,user_id) ON DELETE CASCADE,
    FOREIGN KEY (character_id,user_id) REFERENCES character_sheets(id,owner_id) ON DELETE CASCADE,
    FOREIGN KEY (character_id,revision) REFERENCES character_sheet_revisions ON DELETE CASCADE
);
INSERT INTO campaign_character_bindings(channel_id,user_id,server_id,system,character_id,revision)
SELECT DISTINCT ON (p.channel_id,p.owner_id,c.system_key)
       p.channel_id,p.owner_id,ch.server_id,c.system_key,c.id,c.revision
FROM campaign_play_characters p JOIN character_sheets c ON c.id=p.character_id
JOIN channels ch ON ch.id=p.channel_id JOIN members m ON m.server_id=ch.server_id AND m.user_id=p.owner_id
WHERE p.active_for_checks AND c.system_key IN ('COC7','DND2024')
ORDER BY p.channel_id,p.owner_id,c.system_key,p.session_id DESC;

CREATE TABLE campaign_character_changes (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    channel_id bigint NOT NULL,
    user_id bigint NOT NULL,
    system text NOT NULL,
    kind text NOT NULL CHECK (kind IN ('CHARACTER','VERSION')),
    from_character_id bigint NOT NULL,
    from_revision integer NOT NULL,
    character_id bigint NOT NULL,
    revision integer NOT NULL,
    reason text NOT NULL CHECK (char_length(reason) BETWEEN 1 AND 240),
    status text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','APPROVED','REJECTED','SUPERSEDED')),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    decided_at timestamptz,
    FOREIGN KEY (channel_id,user_id,system) REFERENCES campaign_character_bindings ON DELETE CASCADE,
    FOREIGN KEY (character_id,revision) REFERENCES character_sheet_revisions ON DELETE CASCADE,
    FOREIGN KEY (from_character_id,from_revision) REFERENCES character_sheet_revisions ON DELETE CASCADE
);
CREATE UNIQUE INDEX campaign_character_change_pending ON campaign_character_changes(channel_id,user_id,system,kind)
WHERE status='PENDING';
CREATE INDEX campaign_character_changes_room ON campaign_character_changes(channel_id,id DESC);

CREATE FUNCTION trpg_expire_character_changes() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE campaign_character_changes SET status='SUPERSEDED',decided_at=clock_timestamp()
    WHERE channel_id=NEW.channel_id AND status='PENDING';
    RETURN NEW;
END;
$$;
CREATE TRIGGER expire_character_changes AFTER UPDATE OF rule_system ON campaign_sessions
FOR EACH ROW WHEN (OLD.rule_system IS DISTINCT FROM NEW.rule_system) EXECUTE FUNCTION trpg_expire_character_changes();

-- Approval admits the member before inserting the participant. Older applications lack
-- identity/revision and therefore retain manual first selection.
CREATE FUNCTION trpg_bind_admitted_character() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO campaign_character_bindings(channel_id,user_id,server_id,system,character_id,revision)
    SELECT NEW.channel_id,NEW.user_id,NEW.server_id,c.system_key,c.id,r.revision
    FROM public_campaigns pc JOIN public_campaign_applications a ON a.campaign_id=pc.id
    JOIN character_sheets c ON c.owner_id=a.user_id AND c.id::text=a.character_snapshot->>'characterId'
    JOIN character_sheet_revisions r ON r.character_id=c.id AND r.revision::text=a.character_snapshot->>'revision'
    JOIN campaign_sessions cs ON cs.channel_id=pc.channel_id AND cs.rule_system=c.system_key
    WHERE pc.channel_id=NEW.channel_id AND a.user_id=NEW.user_id AND a.status='APPROVED'
    ON CONFLICT DO NOTHING;
    RETURN NEW;
END;
$$;
CREATE TRIGGER bind_admitted_character AFTER INSERT OR UPDATE OF status ON campaign_participants
FOR EACH ROW WHEN (NEW.status='PLAYER') EXECUTE FUNCTION trpg_bind_admitted_character();
