package chat.tabletop;

import static chat.tabletop.Permissions.MANAGE_MESSAGES;
import static chat.tabletop.Permissions.SEND_MESSAGES;
import static chat.tabletop.Permissions.VIEW_CHANNEL;

import java.util.List;
import java.util.Map;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Service
class Messages {
    static final String QUERY = """
            SELECT m.id,m.channel_id,m.author_id,u.name AS author_name,u.avatar_url,
              m.body,m.created_at,m.edited_at,m.deleted,m.reply_to_id,
              original.deleted AS reply_deleted, author.name AS reply_author_name,
              CASE WHEN NOT m.deleted THEN m.dice_formula END AS dice_formula,
              CASE WHEN NOT m.deleted THEN array_to_string(m.dice_rolls, ',') END AS dice_rolls,
              CASE WHEN NOT m.deleted THEN m.dice_total END AS dice_total,
              CASE WHEN NOT m.deleted THEN m.dice_rule_name END AS dice_rule_name,
              CASE WHEN NOT m.deleted THEN m.dice_check_name END AS dice_check_name,
              CASE WHEN NOT m.deleted THEN m.dice_outcome END AS dice_outcome
            FROM messages m JOIN users u ON u.id=m.author_id
            LEFT JOIN messages original ON original.id=m.reply_to_id
            LEFT JOIN users author ON author.id=original.author_id
            """;

    private static final String VISIBLE = """
            WHERE m.channel_id=? AND 'VIEW_CHANNEL'=ANY(trpg_channel_permissions(m.channel_id,?))
            """;
    private static final int PIN_LIMIT = 20;

    record Updated(Map<String, Object> message) {}
    record PinsChanged(long channelId) {}
    record ReadChanged(long userId) {}

    private final Database db;
    private final Permissions permissions;
    private final ApplicationEventPublisher events;
    private final CampaignPlaySessions playSessions;

    Messages(Database db, Permissions permissions, ApplicationEventPublisher events, CampaignPlaySessions playSessions) {
        this.db = db;
        this.permissions = permissions;
        this.events = events;
        this.playSessions = playSessions;
    }

    @Transactional(readOnly = true)
    List<Map<String, Object>> history(long channel, long user, Long before, Long after) {
        if (before != null && after != null) throw ApiException.invalid("只能指定一个分页位置");
        permissions.requireChannel(channel, user, VIEW_CHANNEL);
        if (after != null) return db.rows(QUERY + VISIBLE + " AND m.id>? ORDER BY m.id LIMIT 50", channel, user, after);
        var page = before == null
                ? db.rows(QUERY + VISIBLE + " ORDER BY m.id DESC LIMIT 50", channel, user)
                : db.rows(QUERY + VISIBLE + " AND m.id<? ORDER BY m.id DESC LIMIT 50", channel, user, before);
        return page.reversed();
    }

    @Transactional
    Map<String, Object> send(long channel, long user, String text, Long replyTo) {
        String body = Input.required(text, 4000, "消息");
        var room = permissions.lockChannel(channel, user, SEND_MESSAGES);
        if (replyTo != null) {
            db.find("SELECT id FROM messages WHERE id=? AND channel_id=? AND NOT deleted", replyTo, channel)
                    .orElseThrow(() -> ApiException.invalid("原消息已删除或不在当前频道"));
        }
        var roll = roll(channel, user, "TABLETOP".equals(room.get("kind")), body);
        return insert(channel, user, roll == null ? body : roll.dice().body(), replyTo, roll);
    }

    @Transactional
    Map<String, Object> sendCharacterCheck(long channel, long user, long session, long character, CharacterChecks.Request request) {
        permissions.lockChannel(channel, user, SEND_MESSAGES);
        var check = playSessions.rollCharacter(channel, user, session, character, request);
        var roll = new MessageRoll(check.result().dice(), check);
        return insert(channel, user, roll.dice().body(), null, roll);
    }

    private record MessageRoll(RuleDice dice, CampaignPlaySessions.CheckRoll linked) {}

    private Map<String, Object> insert(long channel, long user, String body, Long replyTo, MessageRoll result) {
        RuleDice roll = result == null ? null : result.dice();
        long id = (long) db.one("""
                INSERT INTO messages(channel_id,author_id,body,reply_to_id,dice_formula,dice_rolls,dice_total,
                                     dice_rule_name,dice_check_name,dice_outcome)
                VALUES (?,?,?,?,?,string_to_array(?, ',')::integer[],?,?,?,?) RETURNING id
                """, channel, user, body, replyTo,
                roll == null ? null : roll.formula(), roll == null ? null : roll.rolls(),
                roll == null ? null : roll.total(), roll == null ? null : roll.ruleName(),
                roll == null ? null : roll.checkName(), roll == null ? null : roll.outcome()).get("id");
        if (result != null) playSessions.recordSuccess(channel, user, result.linked(), id);
        return publish(id);
    }

    private MessageRoll roll(long channel, long actor, boolean campaign, String body) {
        String expression = DiceRoll.commandExpression(body);
        if (expression == null) return null;
        expression = expression.strip();
        if (expression.isEmpty()) throw ApiException.invalid("请在 /roll 后输入骰式或检定名称，例如 /roll d20 或 /roll 幸运");
        String first = expression.split("(?U)\\s+", 2)[0];
        if ("rule".equalsIgnoreCase(first)) throw ApiException.invalid("服务器自定义检定已停用");
        boolean explicitCard = "card".equalsIgnoreCase(first);
        if (explicitCard || CharacterChecks.startsWithHan(expression)) {
            if (!campaign) throw ApiException.invalid("按名称掷骰需要在已指定规则的跑团频道进行");
            String check = explicitCard ? expression.substring(first.length()).strip() : expression;
            if (check.isEmpty()) throw ApiException.invalid("请在 /roll card 后输入检定名称或标识");
            var linked = playSessions.rollNamedLinked(channel, actor, check);
            return new MessageRoll(linked.result().dice(), linked);
        }
        var builtin = BuiltinRolls.parse(expression);
        return new MessageRoll(builtin == null ? RuleDice.plain(DiceRoll.parseExpression(expression)) : builtin, null);
    }

    @Transactional
    Map<String, Object> markRead(long channel, long user, long message) {
        var position = db.one("""
                INSERT INTO channel_reads(channel_id,user_id,last_read_message_id)
                SELECT m.channel_id,?,m.id FROM messages m
                """ + VISIBLE + """
                  AND m.id=?
                ON CONFLICT (channel_id,user_id) DO UPDATE SET
                  last_read_message_id=GREATEST(channel_reads.last_read_message_id,EXCLUDED.last_read_message_id)
                RETURNING last_read_message_id
                """, user, channel, user, message);
        events.publishEvent(new ReadChanged(user));
        return position;
    }

    @Transactional(readOnly = true)
    List<Map<String, Object>> pins(long channel, long user) {
        permissions.requireChannel(channel, user, VIEW_CHANNEL);
        return db.rows(QUERY + " JOIN channel_pins p ON p.channel_id=m.channel_id AND p.message_id=m.id "
                + VISIBLE + " AND NOT m.deleted ORDER BY p.pinned_at DESC,m.id DESC", channel, user);
    }

    @Transactional
    void setPinned(long channel, long user, long message, boolean pinned) {
        permissions.lockChannel(channel, user, MANAGE_MESSAGES);
        if (!pinned) {
            removePin(channel, message);
            return;
        }
        db.one("SELECT id FROM messages WHERE channel_id=? AND id=? AND NOT deleted", channel, message);
        if (db.find("SELECT message_id FROM channel_pins WHERE channel_id=? AND message_id=?", channel, message).isPresent()) return;
        long count = (long) db.one("""
                SELECT COUNT(*) AS count FROM channel_pins p JOIN messages m ON m.id=p.message_id
                WHERE p.channel_id=? AND NOT m.deleted
                """, channel).get("count");
        if (count >= PIN_LIMIT) throw ApiException.invalid("每个频道最多置顶 " + PIN_LIMIT + " 条消息");
        db.update("INSERT INTO channel_pins(channel_id,message_id) VALUES (?,?)", channel, message);
        events.publishEvent(new PinsChanged(channel));
    }

    private void removePin(long channel, long message) {
        if (db.update("DELETE FROM channel_pins WHERE channel_id=? AND message_id=?", channel, message) > 0) {
            events.publishEvent(new PinsChanged(channel));
        }
    }

    @Transactional
    Map<String, Object> edit(long id, long user, String text, boolean delete) {
        var existing = db.one("SELECT channel_id,author_id,dice_formula FROM messages WHERE id=?", id);
        long channel = (long) existing.get("channelId");
        boolean own = (long) existing.get("authorId") == user;
        permissions.lockChannel(channel, user, delete ? (own ? VIEW_CHANNEL : MANAGE_MESSAGES) : SEND_MESSAGES);
        if (!own && !delete) throw ApiException.forbidden();
        if (!delete && existing.get("diceFormula") != null) {
            throw ApiException.invalid("掷骰结果不能编辑");
        }
        db.one("""
                UPDATE messages SET body=?,deleted=?,edited_at=clock_timestamp()
                WHERE id=? AND NOT deleted RETURNING id
                """, delete ? "" : Input.required(text, 4000, "消息"), delete, id);
        if (delete) {
            removePin(channel, id);
        } else if (db.find("SELECT message_id FROM channel_pins WHERE channel_id=? AND message_id=?", channel, id).isPresent()) {
            events.publishEvent(new PinsChanged(channel));
        }
        return publish(id);
    }

    private Map<String, Object> publish(long id) {
        var message = db.one(QUERY + " WHERE m.id=?", id);
        events.publishEvent(new Updated(message));
        return message;
    }

    @Transactional
    void report(long id, long reporter, String reason) {
        var existing = db.one("SELECT channel_id FROM messages WHERE id=?", id);
        long channel = (long) existing.get("channelId");
        permissions.lockChannel(channel, reporter, VIEW_CHANNEL);
        var current = db.one("SELECT author_id,body FROM messages WHERE id=? AND NOT deleted", id);
        if ((long) current.get("authorId") == reporter) throw ApiException.invalid("不能举报自己的消息");
        db.update("INSERT INTO reports(message_id,reporter_id,body,reason) VALUES (?,?,?,?)",
                id, reporter, current.get("body"), Input.required(reason, 500, "举报原因"));
    }
}

@RestController
@RequestMapping("/api")
class MessagesController {
    private final Messages messages;
    private final RedisState redis;

    MessagesController(Messages messages, RedisState redis) {
        this.messages = messages;
        this.redis = redis;
    }

    record Text(String body, Long replyToId) {}
    record ReadPosition(long messageId) {}
    record Report(String reason) {}

    @GetMapping("/channels/{id}/messages")
    List<Map<String, Object>> history(Accounts.Identity actor, @PathVariable long id,
                                     @RequestParam(required = false) Long before,
                                     @RequestParam(required = false) Long after) {
        return messages.history(id, actor.id(), before, after);
    }

    @PostMapping("/channels/{id}/messages")
    Map<String, Object> send(Accounts.Identity actor, @PathVariable long id, @RequestBody Text body) {
        redis.limit("message", Long.toString(actor.id()), 40, 10);
        return messages.send(id, actor.id(), body.body(), body.replyToId());
    }

    @PostMapping("/channels/{id}/campaign/play-sessions/{session}/characters/{character}/checks")
    Map<String, Object> characterCheck(Accounts.Identity actor, @PathVariable long id, @PathVariable long session,
                                       @PathVariable long character, @RequestBody CharacterChecks.Request request) {
        redis.limit("message", Long.toString(actor.id()), 40, 10);
        return messages.sendCharacterCheck(id, actor.id(), session, character, request);
    }

    @PutMapping("/channels/{id}/read")
    Map<String, Object> markRead(Accounts.Identity actor, @PathVariable long id, @RequestBody ReadPosition position) {
        return messages.markRead(id, actor.id(), position.messageId());
    }

    @GetMapping("/channels/{id}/pins")
    List<Map<String, Object>> pins(Accounts.Identity actor, @PathVariable long id) {
        return messages.pins(id, actor.id());
    }

    @PutMapping("/channels/{id}/pins/{messageId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void pin(Accounts.Identity actor, @PathVariable long id, @PathVariable long messageId) {
        messages.setPinned(id, actor.id(), messageId, true);
    }

    @DeleteMapping("/channels/{id}/pins/{messageId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void unpin(Accounts.Identity actor, @PathVariable long id, @PathVariable long messageId) {
        messages.setPinned(id, actor.id(), messageId, false);
    }

    @PatchMapping("/messages/{id}")
    Map<String, Object> edit(Accounts.Identity actor, @PathVariable long id, @RequestBody Text body) {
        redis.limit("message", Long.toString(actor.id()), 40, 10);
        return messages.edit(id, actor.id(), body.body(), false);
    }

    @DeleteMapping("/messages/{id}")
    Map<String, Object> remove(Accounts.Identity actor, @PathVariable long id) {
        redis.limit("message", Long.toString(actor.id()), 40, 10);
        return messages.edit(id, actor.id(), null, true);
    }

    @PostMapping("/messages/{id}/report")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void report(Accounts.Identity actor, @PathVariable long id, @RequestBody Report body) {
        redis.limit("report", Long.toString(actor.id()), 20, 3600);
        messages.report(id, actor.id(), body.reason());
    }
}
