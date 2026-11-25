ALTER TABLE campaign_sessions
    ADD COLUMN rule_system text CHECK (rule_system IN ('COC7', 'DND2024'));

ALTER TABLE campaign_play_characters
    ADD COLUMN active_for_checks boolean NOT NULL DEFAULT false;

CREATE UNIQUE INDEX campaign_play_characters_active
    ON campaign_play_characters(session_id, owner_id) WHERE active_for_checks;
