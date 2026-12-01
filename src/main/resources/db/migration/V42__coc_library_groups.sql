CREATE TABLE coc_library_groups (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    owner_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    name text NOT NULL,
    description text NOT NULL,
    revision integer NOT NULL DEFAULT 1
);
CREATE INDEX coc_library_groups_owner ON coc_library_groups(owner_id, id);

CREATE TABLE coc_library_group_entries (
    group_id bigint NOT NULL REFERENCES coc_library_groups(id) ON DELETE CASCADE,
    entry_id bigint NOT NULL REFERENCES coc_library_entries(id) ON DELETE CASCADE,
    position integer NOT NULL,
    PRIMARY KEY (group_id, entry_id)
);
CREATE INDEX coc_library_group_entries_entry ON coc_library_group_entries(entry_id);

ALTER TABLE campaign_coc_spell_shares ADD COLUMN bundle jsonb;

CREATE TABLE coc_library_share_imports (
    owner_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    share_id bigint NOT NULL REFERENCES campaign_coc_spell_shares(id) ON DELETE CASCADE,
    PRIMARY KEY (owner_id, share_id)
);
