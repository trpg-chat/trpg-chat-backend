package chat.tabletop;

import java.time.Duration;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

@Component
class RedisState {
    private static final RedisScript<Long> RATE = RedisScript.of("""
            local count = redis.call('INCR', KEYS[1])
            if count == 1 then redis.call('EXPIRE', KEYS[1], ARGV[1]) end
            return count
            """, Long.class);

    private final StringRedisTemplate redis;

    RedisState(StringRedisTemplate redis) {
        this.redis = redis;
    }

    void limit(String bucket, String key, int maximum, int seconds) {
        if (rateLimited(bucket, key, maximum, seconds)) throw ApiException.rateLimited();
    }

    boolean rateLimited(String bucket, String key, int maximum, int seconds) {
        Long count = redis.execute(RATE, List.of("trpg:limit:" + bucket + ":" + Accounts.hash(key)),
                Integer.toString(seconds));
        return count != null && count > maximum;
    }

    void touch(long user) {
        redis.opsForValue().set("trpg:online:" + user, "1", Duration.ofSeconds(45));
    }

    Set<Long> online(Collection<Long> users) {
        var ids = List.copyOf(users);
        if (ids.isEmpty()) return Set.of();
        List<String> values = redis.opsForValue().multiGet(ids.stream().map(id -> "trpg:online:" + id).toList());
        var online = new HashSet<Long>();
        if (values != null) {
            for (int i = 0; i < ids.size(); i++) {
                if (values.get(i) != null) online.add(ids.get(i));
            }
        }
        return online;
    }
}
