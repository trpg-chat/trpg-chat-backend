CREATE TABLE character_rules (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    server_id bigint NOT NULL REFERENCES servers(id) ON DELETE CASCADE,
    name text NOT NULL,
    description text NOT NULL,
    fields jsonb NOT NULL CHECK (jsonb_typeof(fields) = 'array'),
    copy_allowed boolean NOT NULL DEFAULT false,
    source_server_name text,
    revision integer NOT NULL DEFAULT 1,
    UNIQUE (server_id, id)
);

CREATE TABLE character_sheets (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    server_id bigint NOT NULL REFERENCES servers(id) ON DELETE CASCADE,
    owner_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    rule_id bigint NOT NULL,
    rule_name text NOT NULL,
    name text NOT NULL,
    fields jsonb NOT NULL CHECK (jsonb_typeof(fields) = 'array'),
    field_values jsonb NOT NULL CHECK (jsonb_typeof(field_values) = 'array'),
    revision integer NOT NULL DEFAULT 1,
    CHECK (jsonb_array_length(fields) = jsonb_array_length(field_values)),
    FOREIGN KEY (server_id, rule_id) REFERENCES character_rules(server_id, id)
);

CREATE INDEX character_sheets_owner ON character_sheets(server_id, owner_id, id);
