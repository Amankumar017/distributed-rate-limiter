package com.gatekeeper.config;

import com.gatekeeper.gateway.InMemoryRateLimiterProvider;
import com.gatekeeper.gateway.RateLimiterProvider;
import com.gatekeeper.gateway.RedisRateLimiterProvider;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

/**
 * Chooses the rate limiting backend from configuration.
 *
 * Selecting the bean here, rather than annotating each provider with
 * {@code @ConditionalOnProperty}, keeps the decision in one readable place and
 * avoids the mismatch where a condition compares raw strings while the property
 * itself binds through relaxed enum conversion.
 */
@Configuration
public class RateLimiterConfig {

    private static final Logger log = LoggerFactory.getLogger(RateLimiterConfig.class);

    /**
     * Loads the Lua script once at startup.
     *
     * Spring Data Redis sends it via EVALSHA — the SHA1 digest rather than the
     * body — so the script text crosses the wire only the first time, or after
     * a Redis restart clears the script cache. Per request this is a hash, not
     * a payload.
     */
    @Bean
    public RedisScript<List> tokenBucketScript() {
        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("scripts/token_bucket.lua"));
        script.setResultType(List.class);
        return script;
    }

    /**
     * {@link ObjectProvider} resolves the Redis template lazily, so running with
     * the in-memory store does not require a reachable Redis.
     */
    @Bean
    public RateLimiterProvider rateLimiterProvider(
            RateLimitProperties properties,
            ObjectProvider<StringRedisTemplate> redisTemplate,
            RedisScript<List> tokenBucketScript) {

        if (properties.getStore() == RateLimitProperties.Store.REDIS) {
            StringRedisTemplate template = redisTemplate.getIfAvailable();
            if (template == null) {
                throw new IllegalStateException(
                        "gatekeeper.ratelimit.store=REDIS but no StringRedisTemplate is available. "
                                + "Check that spring-boot-starter-data-redis is on the classpath "
                                + "and spring.data.redis.* is configured.");
            }
            log.info("Rate limiting state: REDIS (shared across instances, failOpen={})",
                    properties.isFailOpen());
            return new RedisRateLimiterProvider(template, tokenBucketScript, properties);
        }

        log.info("Rate limiting state: MEMORY (per-instance; limits will not hold across replicas)");
        return new InMemoryRateLimiterProvider(properties);
    }
}
