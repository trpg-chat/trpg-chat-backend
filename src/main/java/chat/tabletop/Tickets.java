package chat.tabletop;

import static chat.tabletop.Permissions.MANAGE_CHANNELS;
import static chat.tabletop.Permissions.VIEW_CHANNEL;

import java.util.List;
import java.util.Map;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@Service
class Tickets {
    private static final String VISIBLE_CAMPAIGN = """
            c.kind='TABLETOP' AND NOT c.archived AND 'VIEW_CHANNEL'=ANY(trpg_channel_permissions(c.id,?))
            """;

    record Board(List<Map<String, Object>> items, List<Map<String, Object>> availableChannels) {}

    private final Database db;
    private final Permissions permissions;
    private final ApplicationEventPublisher events;

    Tickets(Database db, Permissions permissions, ApplicationEventPublisher events) {
        this.db = db;
        this.permissions = permissions;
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
        db.one("SELECT c.id FROM channels c WHERE c.id=? AND c.server_id=? AND " + VISIBLE_CAMPAIGN,
                campaign, server, actor);
        String text = description == null || description.isBlank() ? "" : Input.required(description, 500, "工单说明");
        db.update("INSERT INTO channel_tickets(server_id,board_id,campaign_id,title,description) VALUES (?,?,?,?,?)",
                server, board, campaign, Input.required(title, 80, "工单标题"), text);
        events.publishEvent(new Rooms.AccessChanged(server));
    }

    @Transactional
    void remove(long board, long actor, long ticket) {
        long server = (long) requireBoard(permissions.lockChannel(board, actor, MANAGE_CHANNELS)).get("serverId");
        db.one("""
                DELETE FROM channel_tickets t USING channels c
                WHERE t.board_id=? AND t.id=? AND t.campaign_id=c.id AND
                """ + VISIBLE_CAMPAIGN + " RETURNING t.id", board, ticket, actor);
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

    @DeleteMapping("/{ticket}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(Accounts.Identity actor, @PathVariable long board, @PathVariable long ticket) {
        tickets.remove(board, actor.id(), ticket);
    }
}
