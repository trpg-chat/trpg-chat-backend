-- A saved grid may be calibrated to lines already present in the artwork.
ALTER TABLE tabletop_map_grids ADD COLUMN enabled boolean NOT NULL DEFAULT true;
ALTER TABLE tabletop_files ADD COLUMN encounter_enabled boolean NOT NULL DEFAULT false;

UPDATE tabletop_files f SET encounter_enabled=true
WHERE EXISTS (
    SELECT FROM tabletop_map_tokens t
    WHERE t.channel_id=f.channel_id AND t.file_id=f.id AND t.initiative IS NOT NULL
);

-- Old replicas write the next round directly. Rejecting that write rolls back
-- both parts of their turn change, including clearing the previous actor.
CREATE FUNCTION trpg_require_enabled_encounter() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT (SELECT encounter_enabled FROM tabletop_files WHERE channel_id=NEW.channel_id AND id=NEW.file_id) THEN
        RAISE EXCEPTION 'encounter disabled' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER require_enabled_encounter BEFORE INSERT OR UPDATE OF active_round ON tabletop_map_tokens
FOR EACH ROW WHEN (NEW.active_round IS NOT NULL) EXECUTE FUNCTION trpg_require_enabled_encounter();
