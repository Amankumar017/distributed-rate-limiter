package com.gatekeeper.api;

import com.gatekeeper.config.RateLimitProperties;
import com.gatekeeper.gateway.RateLimiterProvider;
import com.gatekeeper.resilience.CircuitBreaker;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Endpoints used to exercise the gateway. They exist so there is something
 * behind the filter to protect; the interesting behaviour is in the filter.
 */
@RestController
@RequestMapping("/api")
public class DemoController {

    private final RateLimiterProvider provider;
    private final RateLimitProperties properties;
    private final CircuitBreaker circuitBreaker;

    public DemoController(RateLimiterProvider provider,
                          RateLimitProperties properties,
                          CircuitBreaker circuitBreaker) {
        this.provider = provider;
        this.properties = properties;
        this.circuitBreaker = circuitBreaker;
    }

    /** Cheap endpoint to fire load at. */
    @GetMapping("/hello")
    public Map<String, Object> hello() {
        return Map.of(
                "message", "request allowed",
                "timestamp", Instant.now().toString());
    }

    /** Current limiter configuration and backend, for debugging and demos. */
    @GetMapping("/limits")
    public Map<String, Object> limits() {
        // LinkedHashMap rather than Map.of so the response field order is stable
        // and readable; Map.of makes no ordering guarantee.
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("store", provider.storeName());
        body.put("algorithm", properties.getAlgorithm().name());
        body.put("capacity", properties.getCapacity());
        body.put("refillPerSecond", properties.getRefillPerSecond());

        int tracked = provider.trackedClients();
        body.put("trackedClients", tracked >= 0 ? tracked : "not tracked by this store");

        if (properties.getStore() == RateLimitProperties.Store.REDIS) {
            body.put("keyTtlSeconds", properties.getKeyTtlSeconds());
            body.put("failOpen", properties.isFailOpen());
        }
        return body;
    }

    /** Live circuit breaker state, for observing transitions during a demo. */
    @GetMapping("/circuit")
    public Map<String, Object> circuit() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("breaker", circuitBreaker.name());
        body.put("state", circuitBreaker.state().name());
        body.put("failureRate", Math.round(circuitBreaker.failureRate() * 100) / 100.0);
        body.put("recordedCalls", circuitBreaker.recordedCalls());
        body.put("retryAfterMillis", circuitBreaker.retryAfterMillis());
        return body;
    }
}
