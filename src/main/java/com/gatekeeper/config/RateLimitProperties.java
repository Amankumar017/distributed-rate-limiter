package com.gatekeeper.config;

import com.gatekeeper.limiter.Algorithm;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

/**
 * Rate limiting settings, bound from {@code gatekeeper.ratelimit.*} in
 * application.properties (or an environment variable, or a command line flag —
 * Spring resolves all three through the same mechanism).
 *
 * {@code @Validated} makes the constraints below run at startup, so a bad value
 * fails the application fast with a clear message rather than producing
 * nonsense limits at request time.
 */
@Component
@Validated
@ConfigurationProperties(prefix = "gatekeeper.ratelimit")
public class RateLimitProperties {

    /** Master switch, so the gateway can be run with limiting disabled. */
    private boolean enabled = true;

    /** Maximum burst: how many requests a client may make back to back. */
    @Min(1)
    private long capacity = 10;

    /** Sustained rate the bucket refills at. */
    @Positive
    private double refillPerSecond = 5;

    @NotNull
    private Algorithm algorithm = Algorithm.LOCK_FREE;

    /**
     * Warn threshold for the number of distinct clients held in memory.
     *
     * The in-memory registry never evicts, so a large key space grows without
     * bound. Stage 4 replaces it with Redis, where each counter carries a TTL
     * and expiry is the store's job. Until then this exists to make the
     * limitation observable rather than silent.
     */
    @Min(1)
    private int maxTrackedClients = 100_000;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public long getCapacity() {
        return capacity;
    }

    public void setCapacity(long capacity) {
        this.capacity = capacity;
    }

    public double getRefillPerSecond() {
        return refillPerSecond;
    }

    public void setRefillPerSecond(double refillPerSecond) {
        this.refillPerSecond = refillPerSecond;
    }

    public Algorithm getAlgorithm() {
        return algorithm;
    }

    public void setAlgorithm(Algorithm algorithm) {
        this.algorithm = algorithm;
    }

    public int getMaxTrackedClients() {
        return maxTrackedClients;
    }

    public void setMaxTrackedClients(int maxTrackedClients) {
        this.maxTrackedClients = maxTrackedClients;
    }
}
