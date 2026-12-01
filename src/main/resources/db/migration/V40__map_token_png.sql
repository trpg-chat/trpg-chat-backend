ALTER TABLE tabletop_map_tokens ADD UNIQUE (channel_id, id);

ALTER TABLE tabletop_files
    ADD COLUMN token_id bigint UNIQUE,
    ADD FOREIGN KEY (channel_id, token_id) REFERENCES tabletop_map_tokens(channel_id,id) ON DELETE CASCADE,
    ADD CHECK (token_id IS NULL OR content_type='image/png');
