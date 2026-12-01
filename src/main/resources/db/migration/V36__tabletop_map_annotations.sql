CREATE TABLE tabletop_map_annotations (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    channel_id bigint NOT NULL,
    file_id bigint NOT NULL,
    kind text NOT NULL CHECK (kind IN ('pin', 'route', 'fog')),
    label text NOT NULL CHECK (char_length(label) BETWEEN 1 AND 40),
    points jsonb NOT NULL CHECK (jsonb_typeof(points) = 'array'
        AND CASE kind WHEN 'pin' THEN jsonb_array_length(points) = 1
                      WHEN 'fog' THEN jsonb_array_length(points) = 2
                      ELSE jsonb_array_length(points) BETWEEN 2 AND 64 END),
    FOREIGN KEY (channel_id, file_id) REFERENCES tabletop_files(channel_id, id) ON DELETE CASCADE
);

CREATE INDEX tabletop_map_annotations_scene ON tabletop_map_annotations(channel_id, file_id, id);
