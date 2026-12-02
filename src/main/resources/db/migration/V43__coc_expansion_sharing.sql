ALTER TABLE coc_library_groups
    ADD COLUMN is_public boolean NOT NULL DEFAULT false,
    ADD COLUMN share_token uuid UNIQUE;

CREATE TABLE coc_library_group_access (
    group_id bigint NOT NULL REFERENCES coc_library_groups(id) ON DELETE CASCADE,
    user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    direct_access boolean NOT NULL DEFAULT false,
    link_token uuid,
    PRIMARY KEY (group_id, user_id),
    CHECK (direct_access OR link_token IS NOT NULL)
);
CREATE INDEX coc_library_group_access_user ON coc_library_group_access(user_id, group_id);
