ALTER TABLE coc_library_groups
    ALTER COLUMN owner_id DROP NOT NULL,
    ADD COLUMN official_key text UNIQUE,
    ADD CONSTRAINT coc_library_group_ownership CHECK ((owner_id IS NULL) = (official_key IS NOT NULL)),
    ADD CONSTRAINT coc_official_group_visibility CHECK (official_key IS NULL OR (is_public AND share_token IS NULL));

ALTER TABLE coc_library_entries ALTER COLUMN owner_id DROP NOT NULL;
