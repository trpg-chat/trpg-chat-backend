ALTER TABLE messages ADD COLUMN dice_formula text;
ALTER TABLE messages ADD COLUMN dice_rolls integer[];
ALTER TABLE messages ADD COLUMN dice_total integer;
ALTER TABLE messages ADD CONSTRAINT messages_complete_dice_roll
    CHECK (num_nonnulls(dice_formula, dice_rolls, dice_total) IN (0, 3));

CREATE TABLE channel_pins (
    channel_id bigint NOT NULL REFERENCES channels(id) ON DELETE CASCADE,
    message_id bigint NOT NULL,
    pinned_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (channel_id, message_id),
    FOREIGN KEY (channel_id, message_id) REFERENCES messages(channel_id, id)
);
