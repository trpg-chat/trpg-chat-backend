package chat.tabletop;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
class RealtimeEvents {
    static final ChannelTopic TOPIC = new ChannelTopic("trpg-chat:realtime:v1");

    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    RealtimeEvents(StringRedisTemplate redis, ObjectMapper json) {
        this.redis = redis;
        this.json = json;
    }

    @TransactionalEventListener
    void messageUpdated(Messages.Updated updated) {
        publish(Map.of("type", "message", "message", updated.message()));
    }

    @TransactionalEventListener
    void pinsChanged(Messages.PinsChanged updated) {
        publish(Map.of("type", "pins", "channelId", updated.channelId()));
    }

    @TransactionalEventListener
    void tabletopChanged(Tabletop.Changed updated) {
        publish(Map.of("type", "tabletop", "channelId", updated.channelId(), "campaignDetails", updated.campaignDetails()));
    }

    @TransactionalEventListener
    void mapPing(Tabletop.MapPingSent event) {
        publish(Map.of("type", "tabletop", "channelId", event.channelId(), "ping", event.ping()));
    }

    @TransactionalEventListener
    void readChanged(Messages.ReadChanged updated) {
        publish(Map.of("type", "read", "userId", updated.userId()));
    }

    @TransactionalEventListener(fallbackExecution = true)
    void accessChanged(Rooms.AccessChanged event) {
        if (event.serverId() == null) {
            publish(Map.of("type", "access"));
        } else if (event.formerMember() == null) {
            publish(Map.of("type", "access", "serverId", event.serverId()));
        } else {
            publish(Map.of("type", "access", "serverId", event.serverId(), "formerMember", event.formerMember()));
        }
    }

    @TransactionalEventListener
    void placementChanged(RealtimePlacement.Changed event) {
        publish(Map.of("type", "realtime-placement", "serverId", event.serverId()));
    }

    @TransactionalEventListener
    void announcementsChanged(Announcements.Changed event) {
        publish(Map.of("type", "notifications"));
    }

    private void publish(Map<String, Object> event) {
        try {
            redis.convertAndSend(TOPIC.getTopic(), json.writeValueAsString(event));
        } catch (DataAccessException | JsonProcessingException error) {
            // PostgreSQL has already committed. A failed notification must not report a failed write.
            LoggerFactory.getLogger(RealtimeEvents.class).warn("Unable to publish a realtime event", error);
        }
    }
}
