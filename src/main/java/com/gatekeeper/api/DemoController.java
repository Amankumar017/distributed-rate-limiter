package com.gatekeeper.api;

import com.gatekeeper.config.RateLimitProperties;
import com.gatekeeper.gateway.RateLimiterRegistry;
import java.time.Instant;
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

    private final RateLimiterRegistry registry;
    private final RateLimitProperties properties;

    public DemoController(RateLimiterRegistry registry, RateLimitProperties properties) {
        this.registry = registry;
        this.properties = properties;
    }

    /** Cheap endpoint to fire load at. */
    @GetMapping("/hello")
    public Map<String, Object> hello() {
        return Map.of(
                "message", "request allowed",
                "timestamp", Instant.now().toString());
    }

    /** Current limiter configuration and registry size, for debugging and demos. */
    @GetMapping("/limits")
    public Map<String, Object> limits() {
        return Map.of(
                "algorithm", properties.getAlgorithm().name(),
                "capacity", properties.getCapacity(),
                "refillPerSecond", properties.getRefillPerSecond(),
                "trackedClients", registry.size());
    }
}
