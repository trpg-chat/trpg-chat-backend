ALTER TABLE campaign_sessions ADD COLUMN created_at timestamptz;
ALTER TABLE campaign_sessions ALTER COLUMN created_at SET DEFAULT now();

-- A standalone campaign and its backing server were created in the same transaction.
UPDATE campaign_sessions cs SET created_at=s.created_at
FROM public_campaigns pc JOIN servers s ON s.id=pc.server_id
WHERE cs.channel_id=pc.channel_id;
