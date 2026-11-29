CREATE INDEX campaign_play_characters_history
    ON campaign_play_characters(channel_id,owner_id,character_id,session_id DESC);

-- Keep replays from old clients and old HTTP replicas compatible with the added state fields.
CREATE FUNCTION trpg_preserve_new_coc_play_state() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.state_values := jsonb_strip_nulls(jsonb_build_object(
        'san_day_start',OLD.state_values->'san_day_start',
        'san_day_loss',OLD.state_values->'san_day_loss',
        'credit_rating_current',OLD.state_values->'credit_rating_current') || NEW.state_values);
    RETURN NEW;
END;
$$;
CREATE TRIGGER preserve_new_coc_play_state BEFORE UPDATE OF state_values ON campaign_play_characters
FOR EACH ROW EXECUTE FUNCTION trpg_preserve_new_coc_play_state();

CREATE TABLE campaign_coc_growth_rolls (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    channel_id bigint NOT NULL,
    session_id bigint NOT NULL,
    character_id bigint NOT NULL,
    skill_key text NOT NULL,
    skill_label text NOT NULL,
    message_id bigint UNIQUE REFERENCES messages(id) ON DELETE SET NULL,
    opposed boolean NOT NULL,
    marked_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (session_id,channel_id) REFERENCES campaign_play_sessions(id,channel_id) ON DELETE CASCADE,
    FOREIGN KEY (session_id,character_id) REFERENCES campaign_play_characters(session_id,character_id) ON DELETE CASCADE
);
CREATE INDEX campaign_coc_growth_rolls_channel ON campaign_coc_growth_rolls(channel_id,character_id,session_id);

CREATE TABLE campaign_coc_growth_decisions (
    channel_id bigint NOT NULL,
    session_id bigint NOT NULL,
    character_id bigint NOT NULL,
    skill_key text NOT NULL,
    skill_label text NOT NULL,
    marked boolean NOT NULL,
    decided_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (channel_id,session_id,character_id,skill_key),
    FOREIGN KEY (session_id,channel_id) REFERENCES campaign_play_sessions(id,channel_id) ON DELETE CASCADE,
    FOREIGN KEY (session_id,character_id) REFERENCES campaign_play_characters(session_id,character_id) ON DELETE CASCADE
);

CREATE TABLE campaign_coc_growth_cutoffs (
    channel_id bigint NOT NULL,
    character_id bigint NOT NULL,
    session_id bigint NOT NULL,
    settled_through timestamptz NOT NULL,
    PRIMARY KEY (channel_id,character_id,session_id),
    FOREIGN KEY (session_id,channel_id) REFERENCES campaign_play_sessions(id,channel_id) ON DELETE CASCADE,
    FOREIGN KEY (session_id,character_id) REFERENCES campaign_play_characters(session_id,character_id) ON DELETE CASCADE
);

-- Older replicas continue to use the original trigger contract for reusable sheets.
CREATE OR REPLACE FUNCTION trpg_extract_legacy_play_state() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    runtime_keys text[];
    extracted jsonb;
BEGIN
    runtime_keys := CASE NEW.system_key
      WHEN 'COC7' THEN ARRAY['hp_current','mp_current','san_current','san_session_start','san_day_start','san_day_loss','luck_current','credit_rating_current','armor_current','movement_current','cash_current','ammo_current','conditions']
      WHEN 'DND2024' THEN ARRAY['hitPoints','temporaryHitPoints','remainingHitDice','heroicInspiration','deathSaveSuccesses','deathSaveFailures','exhaustion','conditions','pactSlotsRemaining','spellSlots1Remaining','spellSlots2Remaining','spellSlots3Remaining','spellSlots4Remaining','spellSlots5Remaining','spellSlots6Remaining','spellSlots7Remaining','spellSlots8Remaining','spellSlots9Remaining']
      ELSE ARRAY[]::text[] END;
    SELECT COALESCE(jsonb_object_agg(key,value),'{}'::jsonb) INTO extracted
      FROM jsonb_each(NEW.sheet_data) WHERE key=ANY(runtime_keys);
    NEW.legacy_play_state := NEW.legacy_play_state || extracted;
    NEW.sheet_data := NEW.sheet_data - runtime_keys;
    RETURN NEW;
END;
$$;
