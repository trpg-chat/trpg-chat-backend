ALTER TABLE tabletop_map_tokens
    ADD COLUMN size_cells integer NOT NULL DEFAULT 1 CHECK (size_cells BETWEEN 1 AND 6),
    ADD COLUMN hp integer CHECK (hp BETWEEN -99999 AND 99999),
    ADD COLUMN max_hp integer CHECK (max_hp BETWEEN 1 AND 99999),
    ADD COLUMN status_text text NOT NULL DEFAULT '' CHECK (char_length(status_text) <= 80),
    ADD COLUMN initiative integer CHECK (initiative BETWEEN -999 AND 999),
    ADD COLUMN active_round integer CHECK (active_round IS NULL OR (active_round > 0 AND initiative IS NOT NULL)),
    ADD COLUMN profile_version integer NOT NULL DEFAULT 0,
    ADD CHECK (hp <= max_hp);

CREATE UNIQUE INDEX tabletop_map_one_active_turn
    ON tabletop_map_tokens(channel_id, file_id) WHERE active_round IS NOT NULL;
