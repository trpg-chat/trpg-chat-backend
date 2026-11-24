-- Callers creating channels serialize with other channel writes on the server row.
CREATE FUNCTION trpg_default_campaign_lobby(target_server bigint) RETURNS bigint LANGUAGE plpgsql AS $$
DECLARE
    lobby bigint;
BEGIN
    SELECT id INTO lobby
    FROM channels
    WHERE server_id=target_server AND kind='TICKET' AND name='跑团大厅'
      AND category_id IS NULL AND NOT private_channel AND NOT archived
    ORDER BY position,id LIMIT 1;

    IF lobby IS NULL THEN
        INSERT INTO channels(server_id,name,kind,position)
        SELECT target_server,'跑团大厅','TICKET',COALESCE(MAX(position)+1,0)
        FROM channels WHERE server_id=target_server AND category_id IS NULL AND NOT archived
        RETURNING id INTO lobby;
    END IF;

    RETURN lobby;
END;
$$;

SELECT trpg_default_campaign_lobby(s.id)
FROM servers s WHERE NOT EXISTS (
    SELECT FROM channels board WHERE board.server_id=s.id AND board.kind='TICKET' AND NOT board.archived
);

WITH unlinked AS MATERIALIZED (
    SELECT c.id,c.server_id,c.name
    FROM channels c
    WHERE c.kind='TABLETOP' AND NOT c.archived AND NOT EXISTS (
        SELECT FROM channel_tickets t JOIN channels board ON board.id=t.board_id
        WHERE t.campaign_id=c.id AND board.kind='TICKET' AND NOT board.archived
    )
), affected_servers AS (
    SELECT DISTINCT server_id FROM unlinked
), lobbies AS MATERIALIZED (
    SELECT server_id,trpg_default_campaign_lobby(server_id) AS lobby_id FROM affected_servers
)
INSERT INTO channel_tickets(server_id,board_id,campaign_id,title)
SELECT u.server_id,l.lobby_id,u.id,u.name
FROM unlinked u JOIN lobbies l USING (server_id)
ON CONFLICT (board_id,campaign_id) DO NOTHING;
