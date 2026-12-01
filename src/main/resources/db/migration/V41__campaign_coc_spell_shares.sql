CREATE TABLE campaign_coc_spell_shares (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    channel_id bigint NOT NULL REFERENCES campaign_sessions(channel_id) ON DELETE CASCADE,
    sender_id bigint REFERENCES users(id) ON DELETE SET NULL,
    spell jsonb NOT NULL,
    to_all_players boolean NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE INDEX campaign_coc_spell_shares_channel ON campaign_coc_spell_shares(channel_id, id DESC);

CREATE TABLE campaign_coc_spell_recipients (
    share_id bigint NOT NULL REFERENCES campaign_coc_spell_shares(id) ON DELETE CASCADE,
    user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    PRIMARY KEY (share_id, user_id)
);
