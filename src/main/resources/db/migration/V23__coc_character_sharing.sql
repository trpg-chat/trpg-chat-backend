ALTER TABLE character_sheets
    ADD COLUMN share_token uuid,
    ADD CONSTRAINT character_sheet_coc_share CHECK (share_token IS NULL OR system_key = 'COC7');

CREATE UNIQUE INDEX character_sheet_share_token ON character_sheets(share_token) WHERE share_token IS NOT NULL;
