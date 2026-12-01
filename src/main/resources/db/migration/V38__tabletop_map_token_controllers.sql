ALTER TABLE tabletop_map_tokens
    ADD COLUMN controller_id bigint REFERENCES users(id) ON DELETE SET NULL;
