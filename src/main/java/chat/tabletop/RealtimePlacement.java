package chat.tabletop;

import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Service
class RealtimePlacement {
    private static final String DEFAULT = "default";
    private static final String CAPACITY_KEY = "trpg:realtime:capacity:";
    private static final long FRESHNESS_MILLIS = 45_000;
    private final Database db;
    private final Permissions permissions;
    private final StringRedisTemplate redis;
    private final ApplicationEventPublisher events;
    private final List<String> pools;

    record Changed(long serverId) {}
    record Option(String id, boolean available) {}
    record Placement(String pool, List<Option> options) {}
    record Replica(String instance, String node, int connections, int target) {}
    record Capacity(String id, long assignedServers, List<Replica> replicas, boolean telemetryAvailable) {}

    RealtimePlacement(Database db, Permissions permissions, StringRedisTemplate redis,
                      ApplicationEventPublisher events, @Value("${REALTIME_POOLS:default}") String configuredPools) {
        this.db = db;
        this.permissions = permissions;
        this.redis = redis;
        this.events = events;
        this.pools = Arrays.stream((DEFAULT + "," + configuredPools).split(","))
                .map(String::strip).filter(value -> !value.isEmpty()).distinct().toList();
        if (pools.stream().anyMatch(pool -> !pool.matches("[a-z](?:[a-z0-9-]{0,28}[a-z0-9])?"))) {
            throw new IllegalArgumentException("Invalid REALTIME_POOLS entry");
        }
    }

    Placement placement(long server, long user) {
        requireOwner(permissions.server(server, user));
        return placement(assignedPool(server));
    }

    @Transactional
    Placement assign(long server, long user, String pool) {
        requireOwner(permissions.lockServer(server, user));
        if (pool == null || !pools.contains(pool)) throw ApiException.invalid("无效的实时分片");
        var placement = placement(pool);
        if (placement.options().stream().noneMatch(option -> option.id().equals(pool) && option.available())) {
            throw new ApiException(409, "该分片暂不可用，请稍后重试");
        }
        if (db.update("UPDATE servers SET realtime_pool=? WHERE id=? AND realtime_pool<>?", pool, server, pool) > 0) {
            events.publishEvent(new Changed(server));
        }
        return placement;
    }

    private void requireOwner(Permissions.Authority authority) {
        if (!authority.owner()) throw ApiException.forbidden();
    }

    private String assignedPool(long server) {
        return effectivePool((String) db.one("SELECT realtime_pool FROM servers WHERE id=?", server).get("realtimePool"));
    }

    private Placement placement(String current) {
        return new Placement(current, pools.stream()
                .map(pool -> new Option(pool, DEFAULT.equals(pool) || !replicas(pool).isEmpty())).toList());
    }

    String channelPool(Long channel) {
        if (channel == null || channel < 1 || pools.size() == 1) return DEFAULT;
        return db.find("""
                SELECT s.realtime_pool FROM channels c JOIN servers s ON s.id=c.server_id WHERE c.id=?
                """, channel)
                .map(row -> effectivePool((String) row.get("realtimePool"))).orElse(DEFAULT);
    }

    List<Capacity> capacity() {
        var counts = new LinkedHashMap<String, Long>();
        for (var row : db.rows("SELECT realtime_pool,count(*) AS total FROM servers WHERE NOT disabled GROUP BY realtime_pool")) {
            counts.merge(effectivePool((String) row.get("realtimePool")), (Long) row.get("total"), Long::sum);
        }
        return pools.stream().map(pool -> {
            try {
                return new Capacity(pool, counts.getOrDefault(pool, 0L), readReplicas(pool), true);
            } catch (DataAccessException unavailable) {
                return new Capacity(pool, counts.getOrDefault(pool, 0L), List.of(), false);
            }
        }).toList();
    }

    private String effectivePool(String pool) {
        return pools.contains(pool) ? pool : DEFAULT;
    }

    private List<Replica> replicas(String pool) {
        try {
            return readReplicas(pool);
        } catch (DataAccessException unavailable) {
            return List.of();
        }
    }

    private List<Replica> readReplicas(String pool) {
        long now = Instant.now().toEpochMilli();
        var samples = redis.opsForZSet().reverseRangeByScore(CAPACITY_KEY + pool, now - FRESHNESS_MILLIS, Double.POSITIVE_INFINITY);
        var latest = new LinkedHashMap<String, Replica>();
        if (samples != null) {
            for (String sample : samples) {
                var fields = sample.split("\\|", -1);
                if (fields.length != 5) continue;
                try {
                    latest.putIfAbsent(fields[0], new Replica(fields[0], fields[1],
                            Integer.parseInt(fields[2]), Integer.parseInt(fields[3])));
                } catch (NumberFormatException ignored) {
                    // Old or malformed capacity samples are skipped.
                }
            }
        }
        return List.copyOf(latest.values());
    }
}

@RestController
class RealtimePlacementController {
    private final RealtimePlacement placement;

    RealtimePlacementController(RealtimePlacement placement) {
        this.placement = placement;
    }

    @GetMapping("/api/servers/{server}/realtime-placement")
    RealtimePlacement.Placement placement(@PathVariable long server, Accounts.Identity actor) {
        return placement.placement(server, actor.id());
    }

    record Selection(String pool) {}

    @PutMapping("/api/servers/{server}/realtime-placement")
    RealtimePlacement.Placement assign(@PathVariable long server, @RequestBody Selection selection, Accounts.Identity actor) {
        return placement.assign(server, actor.id(), selection.pool());
    }

    @PlatformAdmin
    @GetMapping("/api/admin/realtime-capacity")
    List<RealtimePlacement.Capacity> capacity() {
        return placement.capacity();
    }

    @GetMapping("/internal/realtime-route")
    ResponseEntity<Void> channelRoute(@RequestParam(name = "channelId", required = false) Long channel,
                                      @RequestParam(name = "scope", required = false) String scope) {
        String pool = placement.channelPool("unread".equals(scope) ? null : channel);
        return ResponseEntity.noContent().header("X-Realtime-Pool", pool).build();
    }
}
