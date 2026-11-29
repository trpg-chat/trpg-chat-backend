CREATE TABLE coc_library_entries (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    owner_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    kind text NOT NULL CHECK (kind IN ('ITEM', 'WEAPON', 'SPELL')),
    data jsonb NOT NULL CHECK (jsonb_typeof(data) = 'object'),
    revision integer NOT NULL DEFAULT 1 CHECK (revision > 0)
);
CREATE INDEX coc_library_entries_owner_id ON coc_library_entries(owner_id, id);
