CREATE INDEX CONCURRENTLY messages_created_at_brin ON messages USING brin (created_at) WITH (autosummarize = on);
CREATE INDEX CONCURRENTLY campaign_side_created_at_brin ON campaign_side_messages USING brin (created_at) WITH (autosummarize = on);
