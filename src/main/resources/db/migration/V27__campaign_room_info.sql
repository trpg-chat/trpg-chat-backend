ALTER TABLE campaign_sessions
    ADD COLUMN room_description text NOT NULL DEFAULT '' CHECK (char_length(room_description) <= 500),
    ADD COLUMN room_schedule text NOT NULL DEFAULT '' CHECK (char_length(room_schedule) <= 60),
    ADD COLUMN room_format text CHECK (room_format IN ('ONE_SHOT', 'SHORT', 'LONG')),
    ADD COLUMN room_beginner_friendly boolean NOT NULL DEFAULT false;
