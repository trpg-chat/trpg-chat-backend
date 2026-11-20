CREATE TABLE tabletop_files (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    channel_id bigint NOT NULL REFERENCES channels(id),
    uploader_id bigint NOT NULL REFERENCES users(id),
    name text NOT NULL,
    content_type text NOT NULL CHECK (content_type IN ('application/octet-stream', 'image/png', 'image/jpeg')),
    size integer NOT NULL CHECK (size BETWEEN 1 AND 8388608),
    contents bytea NOT NULL CHECK (octet_length(contents) = size),
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (channel_id, id)
);

CREATE TABLE tabletop_settings (
    channel_id bigint PRIMARY KEY REFERENCES channels(id),
    panels text[] NOT NULL DEFAULT ARRAY['MAP', 'FILES', 'BARRAGE'],
    map_file_id bigint,
    CHECK (panels <@ ARRAY['MAP', 'FILES', 'BARRAGE'] AND cardinality(panels) <= 3),
    FOREIGN KEY (channel_id, map_file_id) REFERENCES tabletop_files(channel_id, id) ON DELETE SET NULL (map_file_id)
);

CREATE TABLE tabletop_barrage (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    channel_id bigint NOT NULL REFERENCES channels(id),
    author_id bigint NOT NULL REFERENCES users(id),
    body text NOT NULL CHECK (char_length(body) BETWEEN 1 AND 300),
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX tabletop_barrage_channel ON tabletop_barrage(channel_id, id DESC);
