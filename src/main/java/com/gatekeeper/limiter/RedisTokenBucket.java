package com.gatekeeper.limiter;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

/**
 * Token bucket whose state lives in Redis, so every gateway instance shares one
 * budget per client.
 *
 * The decision is made by a Lua script running inside Redis rather than by this
 * class. Fetching the count, deciding here, and writing it back would be a
 * read-modify-write with a network round trip inside the race window — the
 * Stage 2 bug, made dramatically easier to hit. Redis runs a script atomically,
 * so the whole sequence is one indivisible operation and one round trip.
 *
 * Instances are cheap and hold no bucket state, so one is created per request
 * rather than cached. That is deliberate: caching them would reintroduce the
 * unbounded map the Redis backend exists to remove.
 */
public class RedisTokenBucket implements RateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RedisTokenBucket.class);

    private final StringRedisTemplate redis;
    private final RedisScript<List> script;
    private final String key;
    private final long capacity;
    private final double refillPerSecond;
    private final long ttlSeconds;
    private final boolean failOpen;

    private long remainingTokens;
    private long retryAfterMillis = -1;

    public RedisTokenBucket(StringRedisTemplate redis,
                            RedisScript<List> script,
                            String key,
                            long capacity,
                            double refillPerSecond,
                            long ttlSeconds,
                            boolean failOpen) {
        this.redis = redis;
        this.script = script;
        this.key = key;
        this.capacity = capacity;
        this.refillPerSecond = refillPerSecond;
        this.ttlSeconds = ttlSeconds;
        this.failOpen = failOpen;
        this.remainingTokens = capacity;
    }

    @Override
    @SuppressWarnings("unchecked")
    public boolean tryConsume(long tokens) {
        if (tokens <= 0) {
            throw new IllegalArgumentException("tokens must be positive, got " + tokens);
        }
        try {
            List<Long> result = redis.execute(
                    script,
                    List.of(key),
                    String.valueOf(capacity),
                    String.valueOf(refillPerSecond),
                    String.valueOf(tokens),
                    String.valueOf(ttlSeconds));

            if (result == null || result.size() < 3) {
                return onRedisFailure(new IllegalStateException("unexpected script result: " + result));
            }

            boolean allowed = result.get(0) == 1L;
            this.remainingTokens = result.get(1);
            this.retryAfterMillis = result.get(2);
            return allowed;

        } catch (Exception e) {
            return onRedisFailure(e);
        }
    }

    /**
     * Decides what happens when Redis is unreachable.
     *
     * There is no safe default here, only a business decision:
     *
     * Fail open admits every request while Redis is down. Availability is
     * preserved, but the limit is not enforced, so an outage of the limiter
     * becomes an unmetered window an attacker can exploit and a chance for the
     * upstream to be overwhelmed.
     *
     * Fail closed rejects every request. The limit holds, but a Redis outage
     * becomes a total outage of the API — the limiter turns into the single
     * point of failure it was meant to protect against.
     *
     * We default to fail open, on the reasoning that a rate limiter is a
     * protective control rather than a security boundary, and a brief unmetered
     * window is less damaging than downing the whole API. A payment or auth
     * endpoint should invert that.
     */
    private boolean onRedisFailure(Exception e) {
        log.warn("Redis unavailable for key {}; failing {}. Cause: {}",
                key, failOpen ? "open (allowing)" : "closed (rejecting)", e.toString());
        this.remainingTokens = failOpen ? capacity : 0;
        this.retryAfterMillis = -1;
        return failOpen;
    }

    @Override
    public long availableTokens() {
        return remainingTokens;
    }

    @Override
    public long retryAfterMillis() {
        return retryAfterMillis;
    }

    @Override
    public String name() {
        return "token-bucket-redis";
    }
}
