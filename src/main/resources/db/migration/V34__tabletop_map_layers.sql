CREATE TABLE tabletop_map_grids (
    channel_id bigint NOT NULL,
    file_id bigint NOT NULL,
    cell_size integer NOT NULL CHECK (cell_size BETWEEN 8 AND 2000),
    visible boolean NOT NULL,
    PRIMARY KEY (channel_id, file_id),
    FOREIGN KEY (channel_id, file_id) REFERENCES tabletop_files(channel_id, id) ON DELETE CASCADE
);

CREATE TABLE tabletop_map_tokens (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    channel_id bigint NOT NULL,
    file_id bigint NOT NULL,
    label text NOT NULL CHECK (char_length(label) BETWEEN 1 AND 40),
    color text NOT NULL CHECK (color IN ('blue', 'green', 'amber', 'red', 'violet')),
    x double precision NOT NULL CHECK (x BETWEEN 0 AND 1),
    y double precision NOT NULL CHECK (y BETWEEN 0 AND 1),
    FOREIGN KEY (channel_id, file_id) REFERENCES tabletop_files(channel_id, id) ON DELETE CASCADE
);

CREATE INDEX tabletop_map_tokens_scene ON tabletop_map_tokens(channel_id, file_id, id);
