package com.gatekeeper.config;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

/**
 * Upstream routing, circuit breaker and retry settings, bound from
 * {@code gatekeeper.gateway.*}.
 */
@Component
@Validated
@ConfigurationProperties(prefix = "gatekeeper.gateway")
public class GatewayProperties {

    /** Base URL requests under /gateway/** are forwarded to. */
    @NotBlank
    private String upstreamBaseUrl = "http://localhost:8080/upstream";

    /**
     * How long to wait for the upstream to respond.
     *
     * A bounded read timeout is what makes the circuit breaker useful: without
     * it, a hung upstream holds request threads indefinitely and the breaker
     * never sees a failure to record.
     */
    @Min(1)
    private long readTimeoutMillis = 2000;

    @Min(1)
    private long connectTimeoutMillis = 1000;

    // --- Circuit breaker ---

    /** Number of recent calls the failure rate is computed over. Max 64. */
    @Min(1)
    private int windowSize = 20;

    /** Calls required before the breaker may trip, so one early failure cannot open it. */
    @Min(1)
    private int minimumCalls = 5;

    /** Failure rate in (0, 1] at which the breaker opens. */
    @DecimalMin("0.01")
    @DecimalMax("1.0")
    private double failureRateThreshold = 0.5;

    /** How long the breaker stays open before admitting probes. */
    @Min(1)
    private long openDurationMillis = 5000;

    /** Consecutive probe successes required to close the breaker again. */
    @Min(1)
    private int halfOpenProbes = 3;

    // --- Retry ---

    /** Total attempts including the first, so 1 disables retrying. */
    @Min(1)
    private int maxAttempts = 3;

    @Min(1)
    private long retryBaseDelayMillis = 50;

    @Min(1)
    private long retryMaxDelayMillis = 1000;

    public String getUpstreamBaseUrl() {
        return upstreamBaseUrl;
    }

    public void setUpstreamBaseUrl(String upstreamBaseUrl) {
        this.upstreamBaseUrl = upstreamBaseUrl;
    }

    public long getReadTimeoutMillis() {
        return readTimeoutMillis;
    }

    public void setReadTimeoutMillis(long readTimeoutMillis) {
        this.readTimeoutMillis = readTimeoutMillis;
    }

    public long getConnectTimeoutMillis() {
        return connectTimeoutMillis;
    }

    public void setConnectTimeoutMillis(long connectTimeoutMillis) {
        this.connectTimeoutMillis = connectTimeoutMillis;
    }

    public int getWindowSize() {
        return windowSize;
    }

    public void setWindowSize(int windowSize) {
        this.windowSize = windowSize;
    }

    public int getMinimumCalls() {
        return minimumCalls;
    }

    public void setMinimumCalls(int minimumCalls) {
        this.minimumCalls = minimumCalls;
    }

    public double getFailureRateThreshold() {
        return failureRateThreshold;
    }

    public void setFailureRateThreshold(double failureRateThreshold) {
        this.failureRateThreshold = failureRateThreshold;
    }

    public long getOpenDurationMillis() {
        return openDurationMillis;
    }

    public void setOpenDurationMillis(long openDurationMillis) {
        this.openDurationMillis = openDurationMillis;
    }

    public int getHalfOpenProbes() {
        return halfOpenProbes;
    }

    public void setHalfOpenProbes(int halfOpenProbes) {
        this.halfOpenProbes = halfOpenProbes;
    }

    public int getMaxAttempts() {
        return maxAttempts;
    }

    public void setMaxAttempts(int maxAttempts) {
        this.maxAttempts = maxAttempts;
    }

    public long getRetryBaseDelayMillis() {
        return retryBaseDelayMillis;
    }

    public void setRetryBaseDelayMillis(long retryBaseDelayMillis) {
        this.retryBaseDelayMillis = retryBaseDelayMillis;
    }

    public long getRetryMaxDelayMillis() {
        return retryMaxDelayMillis;
    }

    public void setRetryMaxDelayMillis(long retryMaxDelayMillis) {
        this.retryMaxDelayMillis = retryMaxDelayMillis;
    }
}
