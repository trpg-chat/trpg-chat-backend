ALTER TABLE servers ADD COLUMN realtime_pool varchar(31) NOT NULL DEFAULT 'default';
CREATE INDEX servers_realtime_pool ON servers(realtime_pool);
