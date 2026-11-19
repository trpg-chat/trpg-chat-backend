ALTER TABLE messages ADD COLUMN reply_to_id bigint;
ALTER TABLE messages ADD CONSTRAINT messages_channel_message_key UNIQUE (channel_id, id);
DROP INDEX messages_channel;
ALTER TABLE messages ADD CONSTRAINT messages_reply_in_channel
    FOREIGN KEY (channel_id, reply_to_id) REFERENCES messages(channel_id, id);

CREATE TABLE channel_reads (
    channel_id bigint NOT NULL REFERENCES channels(id) ON DELETE CASCADE,
    user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    last_read_message_id bigint NOT NULL,
    PRIMARY KEY (channel_id, user_id),
    FOREIGN KEY (channel_id, last_read_message_id) REFERENCES messages(channel_id, id)
);
