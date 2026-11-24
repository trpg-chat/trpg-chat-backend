CREATE TABLE channel_tickets (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    server_id bigint NOT NULL,
    board_id bigint NOT NULL,
    campaign_id bigint NOT NULL,
    title text NOT NULL CHECK (char_length(title) BETWEEN 1 AND 80),
    description text NOT NULL DEFAULT '' CHECK (char_length(description) <= 500),
    UNIQUE (board_id, campaign_id),
    FOREIGN KEY (board_id, server_id) REFERENCES channels(id, server_id) ON DELETE CASCADE,
    FOREIGN KEY (campaign_id, server_id) REFERENCES channels(id, server_id) ON DELETE CASCADE,
    CHECK (board_id <> campaign_id)
);

CREATE INDEX channel_tickets_campaign ON channel_tickets(campaign_id);
