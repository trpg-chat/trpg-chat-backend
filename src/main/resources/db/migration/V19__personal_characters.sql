-- Servers and rules describe a card's source; the account owns its lifetime.
ALTER TABLE character_sheets
    ALTER COLUMN server_id DROP NOT NULL,
    ALTER COLUMN rule_id DROP NOT NULL,
    DROP CONSTRAINT character_sheets_server_id_fkey,
    DROP CONSTRAINT character_sheets_server_id_rule_id_fkey;

ALTER TABLE character_sheets
    ADD CONSTRAINT character_sheets_server_id_fkey
        FOREIGN KEY (server_id) REFERENCES servers(id) ON DELETE SET NULL,
    ADD CONSTRAINT character_sheets_rule_id_fkey
        FOREIGN KEY (rule_id) REFERENCES character_rules(id) ON DELETE SET NULL,
    ADD COLUMN system_key text NOT NULL DEFAULT 'CUSTOM'
        CHECK (system_key IN ('COC7', 'DND2024', 'CUSTOM')),
    ADD COLUMN sheet_data jsonb NOT NULL DEFAULT '{}'::jsonb
        CHECK (jsonb_typeof(sheet_data) = 'object');

CREATE INDEX character_sheets_personal_owner ON character_sheets(owner_id, id);
