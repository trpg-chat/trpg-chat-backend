CREATE TABLE public_campaigns (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    server_id bigint NOT NULL UNIQUE REFERENCES servers(id) ON DELETE CASCADE,
    channel_id bigint NOT NULL UNIQUE,
    description text NOT NULL CHECK (char_length(description) BETWEEN 1 AND 500),
    schedule text NOT NULL CHECK (char_length(schedule) BETWEEN 1 AND 60),
    format text NOT NULL CHECK (format IN ('ONE_SHOT','SHORT','LONG')),
    beginner_friendly boolean NOT NULL,
    capacity integer NOT NULL CHECK (capacity BETWEEN 1 AND 20),
    visibility text NOT NULL CHECK (visibility IN ('PUBLIC','PRIVATE')),
    require_character boolean NOT NULL,
    recruiting boolean NOT NULL DEFAULT true,
    FOREIGN KEY (channel_id,server_id) REFERENCES channels(id,server_id) ON DELETE CASCADE
);

CREATE TABLE public_campaign_invitations (
    campaign_id bigint NOT NULL REFERENCES public_campaigns(id) ON DELETE CASCADE,
    user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    PRIMARY KEY (campaign_id,user_id)
);

CREATE TABLE public_campaign_applications (
    campaign_id bigint NOT NULL REFERENCES public_campaigns(id) ON DELETE CASCADE,
    user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    status text NOT NULL CHECK (status IN ('PENDING','REVISION','APPROVED','REJECTED','WITHDRAWN')),
    note text NOT NULL CHECK (char_length(note) <= 300),
    character_name text,
    character_snapshot jsonb CHECK (character_snapshot IS NULL OR jsonb_typeof(character_snapshot) = 'object'),
    feedback text NOT NULL DEFAULT '' CHECK (char_length(feedback) <= 300),
    revision integer NOT NULL DEFAULT 1 CHECK (revision > 0),
    PRIMARY KEY (campaign_id,user_id),
    CHECK ((character_name IS NULL) = (character_snapshot IS NULL))
);
