package com.gatekeeper.gateway;

import com.gatekeeper.config.RateLimitProperties;
import com.gatekeeper.limiter.RateLimiter;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Keeps one bucket per client inside this JVM.
 *
 * Correct and fast for a single instance, and wrong the moment there is more
 * than one: with N replicas behind a load balancer each client gets N times its
 * intended limit, because no instance can see the others' counts.
 *
 * It also never evicts, so a caller sending random API keys grows the map
 * without bound. Both problems are why {@link RedisRateLimiterProvider} exists;
 * this remains the default for local development, where a Redis dependency
 * would be friction for no benefit.
 */
public class InMemoryRateLimiterProvider implements RateLimiterProvider {

    private static final Logger log = LoggerFactory.getLogger(InMemoryRateLimiterProvider.class);

    private final ConcurrentHashMap<String, RateLimiter> limiters = new ConcurrentHashMap<>();
    private final RateLimitProperties properties;
    private final AtomicBoolean capacityWarningLogged = new AtomicBoolean();

    public InMemoryRateLimiterProvider(RateLimitProperties properties) {
        this.properties = properties;
    }

    /**
     * {@code computeIfAbsent} is atomic. The obvious alternative —
     * {@code if (!map.containsKey(k)) map.put(k, create())} — is a
     * check-then-act race: two threads can both miss, both create a bucket, and
     * one silently replaces the other, handing that client double quota.
     */
    @Override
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
            log.warn("Tracked clients reached {}. This provider does not evict; "
                            + "memory will keep growing. Switch to the Redis store for bounded state.",
                    properties.getMaxTrackedClients());
        }
    }

    @Override
    public int trackedClients() {
        return limiters.size();
    }

    @Override
    public String storeName() {
        return "memory";
    }
}
