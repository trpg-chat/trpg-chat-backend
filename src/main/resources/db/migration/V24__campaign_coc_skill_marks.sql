-- Pending skill marks belong to a campaign and character, never the reusable card.
CREATE TABLE campaign_coc_skill_marks (
    channel_id bigint NOT NULL REFERENCES campaign_sessions(channel_id) ON DELETE CASCADE,
    character_id bigint NOT NULL,
    owner_id bigint NOT NULL,
    skill_key text NOT NULL,
    skill_label text NOT NULL,
    marked_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (channel_id,character_id,skill_key),
    FOREIGN KEY (character_id,owner_id) REFERENCES character_sheets(id,owner_id) ON DELETE CASCADE
);
CREATE TABLE campaign_coc_skill_mark_sources (
    channel_id bigint NOT NULL,
    character_id bigint NOT NULL,
    skill_key text NOT NULL,
    session_id bigint NOT NULL,
    message_id bigint REFERENCES messages(id) ON DELETE SET NULL,
    marked_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (channel_id,character_id,skill_key,session_id),
    FOREIGN KEY (channel_id,character_id,skill_key)
        REFERENCES campaign_coc_skill_marks(channel_id,character_id,skill_key) ON DELETE CASCADE,
    FOREIGN KEY (session_id,channel_id) REFERENCES campaign_play_sessions(id,channel_id) ON DELETE CASCADE,
    FOREIGN KEY (session_id,character_id) REFERENCES campaign_play_characters(session_id,character_id) ON DELETE CASCADE
);
CREATE INDEX campaign_coc_skill_marks_owner ON campaign_coc_skill_marks(channel_id,owner_id);

-- New scene resources also stay out of card data when older replicas save a card.
CREATE OR REPLACE FUNCTION trpg_extract_legacy_play_state() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    runtime_keys text[];
    extracted jsonb;
BEGIN
    runtime_keys := CASE NEW.system_key
      WHEN 'COC7' THEN ARRAY['hp_current','mp_current','san_current','san_session_start','luck_current','armor_current','movement_current','cash_current','ammo_current','conditions']
      WHEN 'DND2024' THEN ARRAY['hitPoints','temporaryHitPoints','remainingHitDice','heroicInspiration','deathSaveSuccesses','deathSaveFailures','exhaustion','conditions','pactSlotsRemaining','spellSlots1Remaining','spellSlots2Remaining','spellSlots3Remaining','spellSlots4Remaining','spellSlots5Remaining','spellSlots6Remaining','spellSlots7Remaining','spellSlots8Remaining','spellSlots9Remaining']
      ELSE ARRAY[]::text[] END;
    SELECT COALESCE(jsonb_object_agg(key,value),'{}'::jsonb) INTO extracted
      FROM jsonb_each(NEW.sheet_data) WHERE key=ANY(runtime_keys);
    NEW.legacy_play_state := NEW.legacy_play_state || extracted;
    NEW.sheet_data := NEW.sheet_data - runtime_keys;
    RETURN NEW;
END;
$$;
UPDATE character_sheets SET sheet_data=sheet_data WHERE system_key='COC7'
  AND sheet_data ?| ARRAY['armor_current','movement_current','cash_current','ammo_current'];
