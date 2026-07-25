package com.gatekeeper.gateway;

import com.gatekeeper.config.RateLimitProperties;
import com.gatekeeper.limiter.RateLimiter;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Holds one rate limiter per client.
 *
 * A single shared bucket would let one noisy client consume everybody's quota,
 * so isolation per client is the whole point: each API key gets an independent
 * budget.
 *
 * KNOWN LIMITATION: this map has no eviction, so a client that appears once is
 * remembered forever. That is bounded-memory-unsafe against a large or hostile
 * key space. Stage 4 replaces it with Redis, where each counter carries a TTL
 * and expiry becomes the store's responsibility. Until then {@link #size()} is
 * published as a metric so the growth is visible rather than silent.
 */
@Component
public class RateLimiterRegistry {

    private static final Logger log = LoggerFactory.getLogger(RateLimiterRegistry.class);

    private final ConcurrentHashMap<String, RateLimiter> limiters = new ConcurrentHashMap<>();
    private final RateLimitProperties properties;
    private final AtomicBoolean capacityWarningLogged = new AtomicBoolean();

    public RateLimiterRegistry(RateLimitProperties properties) {
        this.properties = properties;
    }

    /**
     * Returns this client's limiter, creating it on first sight.
     *
     * {@code computeIfAbsent} is atomic. The obvious alternative —
     * {@code if (!map.containsKey(k)) map.put(k, create())} — is a
     * check-then-act race: two threads can both miss, both create a bucket, and
     * one silently replaces the other, handing that client double quota. It is
     * the same class of bug we removed from the bucket itself in Stage 2.
     */
    public RateLimiter forClient(String clientId) {
        return limiters.computeIfAbsent(clientId, id -> {
            warnIfOverCapacity();
            return properties.getAlgorithm().create(
                    properties.getCapacity(), properties.getRefillPerSecond());
        });
    }

    private void warnIfOverCapacity() {
        if (limiters.size() >= properties.getMaxTrackedClients()
                && capacityWarningLogged.compareAndSet(false, true)) {
            log.warn("Tracked clients reached {}. The in-memory registry does not evict; "
                            + "memory will keep growing until Redis-backed state replaces it.",
                    properties.getMaxTrackedClients());
        }
    }

    /** Number of distinct clients currently held. Exposed for monitoring. */
    public int size() {
        return limiters.size();
    }
}
