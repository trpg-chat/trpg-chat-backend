ALTER TABLE character_sheets
    ADD COLUMN legacy_play_state jsonb NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(legacy_play_state)='object'),
    ADD CONSTRAINT character_sheets_id_owner_unique UNIQUE (id,owner_id);

-- Retain legacy values verbatim, including values written by older rolling replicas.
CREATE FUNCTION trpg_extract_legacy_play_state() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    runtime_keys text[];
    extracted jsonb;
BEGIN
    runtime_keys := CASE NEW.system_key
      WHEN 'COC7' THEN ARRAY['hp_current','mp_current','san_current','san_session_start','luck_current','conditions']
      WHEN 'DND2024' THEN ARRAY['hitPoints','temporaryHitPoints','remainingHitDice','heroicInspiration','deathSaveSuccesses','deathSaveFailures','exhaustion','conditions','pactSlotsRemaining','spellSlots1Remaining','spellSlots2Remaining','spellSlots3Remaining','spellSlots4Remaining','spellSlots5Remaining','spellSlots6Remaining','spellSlots7Remaining','spellSlots8Remaining','spellSlots9Remaining']
      ELSE ARRAY[]::text[] END;
    SELECT COALESCE(jsonb_object_agg(key,value),'{}'::jsonb) INTO extracted
      FROM jsonb_each(NEW.sheet_data) WHERE key=ANY(runtime_keys);
    NEW.legacy_play_state := NEW.legacy_play_state || extracted;
    NEW.sheet_data := NEW.sheet_data - runtime_keys;
    RETURN NEW;
END;
$$;
CREATE TRIGGER extract_legacy_play_state BEFORE INSERT OR UPDATE ON character_sheets
FOR EACH ROW EXECUTE FUNCTION trpg_extract_legacy_play_state();
UPDATE character_sheets SET sheet_data=sheet_data WHERE system_key IN ('COC7','DND2024');

CREATE TABLE campaign_play_sessions (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    channel_id bigint NOT NULL REFERENCES campaign_sessions(channel_id) ON DELETE CASCADE,
    started_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    ended_at timestamptz,
    UNIQUE (id,channel_id),
    CHECK (ended_at IS NULL OR ended_at>=started_at)
);
CREATE UNIQUE INDEX campaign_play_sessions_one_open ON campaign_play_sessions(channel_id) WHERE ended_at IS NULL;
CREATE INDEX campaign_play_sessions_history ON campaign_play_sessions(channel_id,id DESC);
CREATE TABLE campaign_play_characters (
    session_id bigint NOT NULL,
    channel_id bigint NOT NULL,
    character_id bigint NOT NULL,
    owner_id bigint NOT NULL,
    revision integer NOT NULL DEFAULT 1 CHECK (revision>0),
    state_values jsonb NOT NULL CHECK (jsonb_typeof(state_values)='object'),
    PRIMARY KEY (session_id,character_id),
    FOREIGN KEY (session_id,channel_id) REFERENCES campaign_play_sessions(id,channel_id) ON DELETE CASCADE,
    FOREIGN KEY (character_id,owner_id) REFERENCES character_sheets(id,owner_id) ON DELETE CASCADE
);
CREATE INDEX campaign_play_characters_owner ON campaign_play_characters(session_id,owner_id);
