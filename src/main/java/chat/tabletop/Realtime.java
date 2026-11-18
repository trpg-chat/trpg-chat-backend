package chat.tabletop;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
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
class Realtime extends TextWebSocketHandler {
    private record Connection(WebSocketSession socket, long channel, long user, String token) {}

    private final Map<String, Connection> sessions = new ConcurrentHashMap<>();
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

    @TransactionalEventListener
    void publish(Messages.Updated updated) throws JsonProcessingException {
        var data = new TextMessage(json.writeValueAsString(Map.of("type", "message", "message", updated.message())));
        for (var connection : sessions.values()) {
            if (connection.channel() != updated.channel() || !verify(connection)) continue;
            try {
                connection.socket().sendMessage(data);
            } catch (IOException | IllegalStateException error) {
                close(connection, CloseStatus.SERVER_ERROR);
            }
        }
    }

    @TransactionalEventListener(fallbackExecution = true)
    void checkAccess(Rooms.AccessChanged event) {
        for (var connection : sessions.values()) verify(connection);
    }

    @Scheduled(fixedDelay = 15000)
    void heartbeat() {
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
class SocketConfig implements WebSocketConfigurer {
    private final Realtime realtime;
    private final Accounts accounts;
    private final RedisState redis;

    SocketConfig(Realtime realtime, Accounts accounts, RedisState redis) {
        this.realtime = realtime;
        this.accounts = accounts;
        this.redis = redis;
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
