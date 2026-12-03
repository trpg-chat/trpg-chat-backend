package chat.tabletop;

import static chat.tabletop.Permissions.MANAGE_CHANNELS;
import static chat.tabletop.Permissions.VIEW_CHANNEL;

import java.util.List;
import java.util.Map;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Service
class Tickets {
    private static final String VISIBLE_CAMPAIGN = """
            c.kind='TABLETOP' AND NOT c.archived AND 'VIEW_CHANNEL'=ANY(trpg_channel_permissions(c.id,?))
            """;

    record Board(List<Map<String, Object>> items, List<Map<String, Object>> availableChannels) {}

    private final Database db;
    private final Permissions permissions;
    private final Rooms rooms;
    private final ApplicationEventPublisher events;

    Tickets(Database db, Permissions permissions, Rooms rooms, ApplicationEventPublisher events) {
        this.db = db;
        this.permissions = permissions;
        this.rooms = rooms;
        this.events = events;
    }

    @Transactional(readOnly = true)
    Board board(long board, long actor) {
        var room = requireBoard(permissions.requireChannel(board, actor, VIEW_CHANNEL));
        var items = db.rows("""
                SELECT t.id,t.title,t.description,c.id AS channel_id,c.name AS channel_name,s.started
                FROM channel_tickets t JOIN channels c ON c.id=t.campaign_id
                JOIN campaign_sessions s ON s.channel_id=c.id
                WHERE t.board_id=? AND
                """ + VISIBLE_CAMPAIGN + " ORDER BY t.id DESC", board, actor);
        var available = ((List<?>) room.get("permissions")).contains(MANAGE_CHANNELS)
                ? db.rows("SELECT c.id,c.name FROM channels c WHERE c.server_id=? AND " + VISIBLE_CAMPAIGN
                        + " ORDER BY c.name,c.id", room.get("serverId"), actor)
                : List.<Map<String, Object>>of();
        return new Board(items, available);
    }

    @Transactional
    void add(long board, long actor, long campaign, String title, String description) {
        long server = (long) requireBoard(permissions.lockChannel(board, actor, MANAGE_CHANNELS)).get("serverId");
        var channel = db.one("SELECT c.name FROM channels c WHERE c.id=? AND c.server_id=? AND " + VISIBLE_CAMPAIGN,
                campaign, server, actor);
        String label = title == null ? (String) channel.get("name") : Input.required(title, 80, "卡片标题");
        addEntry(server, board, campaign, label, description);
    }

    @Transactional
    Map<String, Object> create(long board, long actor, String name, String description, boolean audienceAllowed) {
        var lobby = requireBoard(permissions.lockChannel(board, actor, MANAGE_CHANNELS));
        long server = (long) lobby.get("serverId");
        permissions.server(server, actor).require(MANAGE_CHANNELS);
        var channel = rooms.insertChannel(server, actor, name, (Long) lobby.get("categoryId"), !audienceAllowed, "TABLETOP");
        addEntry(server, board, (long) channel.get("id"), (String) channel.get("name"), description);
        return channel;
    }

    private void addEntry(long server, long board, long campaign, String title, String description) {
        String text = description == null || description.isBlank() ? "" : Input.required(description, 500, "跑团简介");
        rooms.addCampaignEntry(server, board, campaign, title, text);
        events.publishEvent(new Rooms.AccessChanged(server));
    }

    @Transactional
    void remove(long board, long actor, long ticket) {
        long server = (long) requireBoard(permissions.lockChannel(board, actor, MANAGE_CHANNELS)).get("serverId");
        var entry = db.one("""
                SELECT t.campaign_id FROM channel_tickets t JOIN channels c ON c.id=t.campaign_id
                WHERE t.board_id=? AND t.id=? AND
                """ + VISIBLE_CAMPAIGN, board, ticket, actor);
        if (db.find("""
                SELECT 1 FROM channel_tickets t JOIN channels b ON b.id=t.board_id
                WHERE t.campaign_id=? AND t.board_id<>? AND b.kind='TICKET' AND NOT b.archived LIMIT 1
                """, entry.get("campaignId"), board).isEmpty()) {
            throw new ApiException(409, "这是该跑团的最后一个大厅入口，请先关联到其他大厅，或在频道中归档该团");
        }
        db.update("DELETE FROM channel_tickets WHERE board_id=? AND id=?", board, ticket);
        events.publishEvent(new Rooms.AccessChanged(server));
    }

    private static Map<String, Object> requireBoard(Map<String, Object> room) {
        if (!"TICKET".equals(room.get("kind"))) throw ApiException.missing();
        return room;
    }
}

@RestController
@RequestMapping("/api/channels/{board}/tickets")
class TicketsController {
    record TicketInput(long channelId, String title, String description) {}
    record CampaignInput(String name, String description, Boolean audienceAllowed) {}

    private final Tickets tickets;

    TicketsController(Tickets tickets) {
        this.tickets = tickets;
    }

    @GetMapping
    Tickets.Board board(Accounts.Identity actor, @PathVariable long board) {
        return tickets.board(board, actor.id());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void add(Accounts.Identity actor, @PathVariable long board, @RequestBody TicketInput input) {
        tickets.add(board, actor.id(), input.channelId(), input.title(), input.description());
    }

    @PostMapping("/campaigns")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> create(Accounts.Identity actor, @PathVariable long board, @RequestBody CampaignInput input) {
        return tickets.create(board, actor.id(), input.name(), input.description(), !Boolean.FALSE.equals(input.audienceAllowed()));
    }

    @DeleteMapping("/{ticket}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(Accounts.Identity actor, @PathVariable long board, @PathVariable long ticket) {
        tickets.remove(board, actor.id(), ticket);
    }
}
