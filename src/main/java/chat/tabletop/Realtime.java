package chat.tabletop;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.SubscriptionListener;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.PingMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

@Component
@Profile("!api")
class Realtime extends TextWebSocketHandler implements MessageListener, SubscriptionListener {
    private record Connection(WebSocketSession socket, long channel, long user, String token) {}

    private final Map<String, Connection> sessions = new ConcurrentHashMap<>();
    private final AtomicBoolean subscribedBefore = new AtomicBoolean();
    private final AtomicBoolean resync = new AtomicBoolean();
    private final Accounts accounts;
    private final Rooms rooms;
    private final RedisState redis;
    private final ObjectMapper json;

    Realtime(Accounts accounts, Rooms rooms, RedisState redis, ObjectMapper json) {
        this.accounts = accounts;
        this.rooms = rooms;
        this.redis = redis;
        this.json = json;
    }

    boolean allowed(long channel, long user, String token) {
        try {
            if (accounts.authenticate(token).filter(identity -> identity.id() == user).isEmpty()) return false;
            rooms.channel(channel, user);
            return true;
        } catch (ApiException error) {
            return false;
        }
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession socket) throws IOException {
        socket.setTextMessageSizeLimit(1024);
        var connection = new Connection(new ConcurrentWebSocketSessionDecorator(socket, 5000, 64 * 1024),
                (long) socket.getAttributes().get("channel"), (long) socket.getAttributes().get("user"),
                (String) socket.getAttributes().get("token"));
        sessions.put(socket.getId(), connection);
        if (!allowed(connection.channel(), connection.user(), connection.token())) {
            close(connection, CloseStatus.POLICY_VIOLATION);
        } else {
            redis.touch(connection.user());
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession socket, CloseStatus status) {
        sessions.remove(socket.getId());
    }

    @Override
    public void handleTransportError(WebSocketSession socket, Throwable error) {
        var connection = sessions.get(socket.getId());
        if (connection != null) close(connection, CloseStatus.SERVER_ERROR);
    }

    @Override
    public void onMessage(Message notification, byte[] pattern) {
        byte[] body = notification.getBody();
        try {
            var event = json.readTree(body);
            if (event == null) return;
            switch (event.path("type").asText()) {
                case "message" -> {
                    long channel = event.path("message").path("channelId").asLong();
                    if (channel > 0) broadcast(channel, new TextMessage(body));
                }
                case "access" -> sessions.values().forEach(this::verify);
                default -> { }
            }
        } catch (IOException error) {
            LoggerFactory.getLogger(Realtime.class).warn("Unable to decode a realtime event");
        }
    }

    private void broadcast(long channel, TextMessage data) {
        for (var connection : sessions.values()) {
            if (connection.channel() != channel || !verify(connection)) continue;
            try {
                connection.socket().sendMessage(data);
            } catch (IOException | IllegalStateException error) {
                close(connection, CloseStatus.SERVER_ERROR);
            }
        }
    }

    @Override
    public void onChannelSubscribed(byte[] channel, long count) {
        if (subscribedBefore.getAndSet(true)) requireResync();
    }

    void requireResync() {
        resync.set(true);
    }

    @Scheduled(fixedDelay = 15000)
    void heartbeat() {
        if (resync.getAndSet(false)) {
            // Redis Pub/Sub cannot replay gaps. Reconnecting clients reload PostgreSQL history.
            reconnectClients();
            return;
        }
        for (var connection : sessions.values()) {
            if (!verify(connection)) continue;
            try {
                connection.socket().sendMessage(new PingMessage());
                redis.touch(connection.user());
            } catch (IOException | IllegalStateException error) {
                close(connection, CloseStatus.SERVER_ERROR);
            }
        }
    }

    @PreDestroy
    void reconnectClients() {
        sessions.values().forEach(connection -> close(connection, CloseStatus.SERVICE_RESTARTED));
    }

    private boolean verify(Connection connection) {
        if (connection.socket().isOpen() && allowed(connection.channel(), connection.user(), connection.token())) return true;
        close(connection, CloseStatus.POLICY_VIOLATION);
        return false;
    }

    private void close(Connection connection, CloseStatus status) {
        sessions.remove(connection.socket().getId());
        try {
            connection.socket().close(status);
        } catch (IOException ignored) {
            // A failed transport may already be closed.
        }
    }
}

@Configuration
@EnableWebSocket
@EnableScheduling
@Profile("!api")
class SocketConfig implements WebSocketConfigurer {
    private final Realtime realtime;
    private final Accounts accounts;
    private final RedisState redis;

    SocketConfig(Realtime realtime, Accounts accounts, RedisState redis) {
        this.realtime = realtime;
        this.accounts = accounts;
        this.redis = redis;
    }

    @Bean(defaultCandidate = false)
    ThreadPoolTaskExecutor realtimeDispatchExecutor() {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(512);
        executor.setThreadNamePrefix("realtime-dispatch-");
        executor.setRejectedExecutionHandler((task, pool) -> realtime.requireResync());
        return executor;
    }

    @Bean(defaultCandidate = false)
    SimpleAsyncTaskExecutor realtimeSubscriptionExecutor() {
        return new SimpleAsyncTaskExecutor("realtime-subscription-");
    }

    @Bean
    RedisMessageListenerContainer realtimeSubscriptions(RedisConnectionFactory connections,
            @Qualifier("realtimeDispatchExecutor") ThreadPoolTaskExecutor dispatch,
            @Qualifier("realtimeSubscriptionExecutor") SimpleAsyncTaskExecutor subscription) {
        var listener = new RedisMessageListenerContainer();
        listener.setConnectionFactory(connections);
        listener.setTaskExecutor(dispatch);
        listener.setSubscriptionExecutor(subscription);
        listener.addMessageListener(realtime, RealtimeEvents.TOPIC);
        return listener;
    }

    @Bean
    HealthIndicator realtimeSubscriptionHealth(RedisMessageListenerContainer realtimeSubscriptions) {
        return () -> realtimeSubscriptions.isListening() ? Health.up().build() : Health.down().build();
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(realtime, "/ws").addInterceptors(new HandshakeInterceptor() {
            @Override
            public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                           WebSocketHandler handler, Map<String, Object> attributes) {
                var servlet = ((ServletServerHttpRequest) request).getServletRequest();
                try {
                    String token = Accounts.sessionToken(servlet);
                    var actor = accounts.authenticate(token);
                    if (actor.isEmpty()) {
                        response.setStatusCode(HttpStatus.UNAUTHORIZED);
                        return false;
                    }
                    redis.limit("socket", Long.toString(actor.get().id()), 60, 60);
                    long id = Long.parseLong(servlet.getParameter("channelId"));
                    if (!WebAccess.sameOrigin(servlet) || !realtime.allowed(id, actor.get().id(), token)) {
                        response.setStatusCode(HttpStatus.FORBIDDEN);
                        return false;
                    }
                    attributes.put("user", actor.get().id());
                    attributes.put("token", token);
                    attributes.put("channel", id);
                    return true;
                } catch (NumberFormatException error) {
                    response.setStatusCode(HttpStatus.BAD_REQUEST);
                    return false;
                } catch (ApiException error) {
                    response.setStatusCode(HttpStatus.valueOf(error.status));
                    return false;
                }
            }

            @Override
            public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                       WebSocketHandler handler, Exception error) {}
        });
    }
}
