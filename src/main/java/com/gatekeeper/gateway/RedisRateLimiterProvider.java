package com.gatekeeper.gateway;

import com.gatekeeper.config.RateLimitProperties;
import com.gatekeeper.limiter.RateLimiter;
import com.gatekeeper.limiter.RedisTokenBucket;
import java.util.List;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

/**
 * Keeps bucket state in Redis, so every gateway instance enforces one shared
 * budget per client.
 *
 * Two problems are solved at once. State is shared, so three replicas no longer
 * grant a client triple its limit. And each key carries a TTL, so an idle
 * client's state expires on its own — the unbounded map in
 * {@link InMemoryRateLimiterProvider} disappears without needing an eviction
 * sweep.
 *
 * The cost is a network round trip on every request, and a new failure mode:
 * Redis itself can be unavailable. {@link RedisTokenBucket} handles that.
 */
public class RedisRateLimiterProvider implements RateLimiterProvider {

    private static final String KEY_PREFIX = "gatekeeper:rl:";

    private final StringRedisTemplate redis;
    private final RedisScript<List> tokenBucketScript;
    private final RateLimitProperties properties;

    public RedisRateLimiterProvider(StringRedisTemplate redis,
                                    RedisScript<List> tokenBucketScript,
                                    RateLimitProperties properties) {
        this.redis = redis;
        this.tokenBucketScript = tokenBucketScript;
        this.properties = properties;
    }

    /**
     * Builds a new handle per call rather than caching one per client.
     *
     * The object holds no bucket state — that lives in Redis — so it is little
     * more than a key plus configuration. Caching them in a map would rebuild
     * the unbounded growth this provider exists to eliminate.
     */
    @Override
    public RateLimiter forClient(String clientId) {
        return new RedisTokenBucket(
                redis,
                tokenBucketScript,
                KEY_PREFIX + clientId,
                properties.getCapacity(),
                properties.getRefillPerSecond(),
                properties.getKeyTtlSeconds(),
                properties.isFailOpen());
    }

    @Override
    public String storeName() {
        return "redis";
    }
}
