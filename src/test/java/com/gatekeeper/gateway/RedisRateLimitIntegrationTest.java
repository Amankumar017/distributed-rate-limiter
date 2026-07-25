package com.gatekeeper.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Exercises the Redis-backed limiter against a real Redis.
 *
 * The tests skip rather than fail when Redis is unreachable, so a checkout
 * without {@code docker compose up} still gets a green build. Testcontainers
 * would remove the conditional entirely by starting Redis as part of the test
 * run; that is the next improvement here.
 */
@SpringBootTest(properties = {
        "gatekeeper.ratelimit.store=REDIS",
        "gatekeeper.ratelimit.capacity=5",
        "gatekeeper.ratelimit.refill-per-second=1",
        "gatekeeper.ratelimit.key-ttl-seconds=60",
        "spring.data.redis.host=localhost",
        "spring.data.redis.port=6379",
        "spring.data.redis.timeout=500ms",
        "spring.data.redis.lettuce.pool.enabled=false"
})
@AutoConfigureMockMvc
class RedisRateLimitIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private StringRedisTemplate redis;

    @BeforeEach
    void requireRedis() {
        try {
            redis.getConnectionFactory().getConnection().ping();
        } catch (Exception e) {
            Assumptions.abort("Redis is not reachable on localhost:6379 - skipping. "
                    + "Start it with: docker compose up -d");
        }
    }

    /** A fresh key per test, so a previous run's leftover state cannot skew results. */
    private String uniqueKey() {
        return "itest-" + UUID.randomUUID();
    }

    @Test
    @DisplayName("the limit is enforced through Redis")
    void enforcesLimitViaRedis() throws Exception {
        String key = uniqueKey();

        for (int i = 0; i < 5; i++) {
            mockMvc.perform(get("/api/hello").header("X-API-Key", key))
                    .andExpect(status().isOk());
        }
        mockMvc.perform(get("/api/hello").header("X-API-Key", key))
                .andExpect(status().isTooManyRequests());
    }

    @Test
    @DisplayName("the script writes state and sets a TTL, so idle keys expire")
    void writesStateWithTtl() throws Exception {
        String key = uniqueKey();
        mockMvc.perform(get("/api/hello").header("X-API-Key", key))
                .andExpect(status().isOk());

        String redisKey = "gatekeeper:rl:key:" + key;
        assertTrue(redis.hasKey(redisKey), "the script should have written bucket state");

        Long ttl = redis.getExpire(redisKey);
        // Without a TTL these keys would accumulate forever, which is the whole
        // reason the Redis backend replaces the unbounded in-memory map.
        assertTrue(ttl != null && ttl > 0 && ttl <= 60,
                "expected a positive TTL of at most 60s, got " + ttl);
    }

    @Test
    @DisplayName("clients remain isolated from one another")
    void clientsAreIsolated() throws Exception {
        String noisy = uniqueKey();
        String quiet = uniqueKey();

        for (int i = 0; i < 6; i++) {
            mockMvc.perform(get("/api/hello").header("X-API-Key", noisy));
        }
        mockMvc.perform(get("/api/hello").header("X-API-Key", noisy))
                .andExpect(status().isTooManyRequests());

        mockMvc.perform(get("/api/hello").header("X-API-Key", quiet))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("the reported store is redis, not the in-memory fallback")
    void usesRedisStore() throws Exception {
        String body = mockMvc.perform(get("/api/limits").header("X-API-Key", uniqueKey()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertTrue(body.contains("\"store\":\"redis\""),
                "expected the redis store to be active, got: " + body);
    }

    @Test
    @DisplayName("state is shared, so a second consumer sees the first one's spend")
    void stateIsSharedAcrossConsumers() throws Exception {
        String key = uniqueKey();
        String redisKey = "gatekeeper:rl:key:" + key;

        for (int i = 0; i < 3; i++) {
            mockMvc.perform(get("/api/hello").header("X-API-Key", key))
                    .andExpect(status().isOk());
        }

        // Reading the shared state directly is what a second gateway instance
        // would see. In-memory state would be invisible to anyone but this JVM.
        String tokens = (String) redis.opsForHash().get(redisKey, "tokens");
        assertEquals(2, (long) Double.parseDouble(tokens),
                "expected 2 tokens left in shared state after spending 3 of 5");
    }
}
