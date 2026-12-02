ALTER TABLE tabletop_map_grids
    ADD COLUMN offset_x integer NOT NULL DEFAULT 0 CHECK (offset_x >= 0 AND offset_x < cell_size),
    ADD COLUMN offset_y integer NOT NULL DEFAULT 0 CHECK (offset_y >= 0 AND offset_y < cell_size);
