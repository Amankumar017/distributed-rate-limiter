package com.gatekeeper.resilience;

/**
 * Thrown when a call is rejected because the breaker is open.
 *
 * Deliberately distinct from the failures that tripped the breaker: this is not
 * an upstream error, it is a decision not to call the upstream at all. Callers
 * translate it to 503 with a Retry-After, whereas an actual upstream failure
 * maps to 502.
 */
public class CircuitBreakerOpenException extends RuntimeException {

    private final String breakerName;
    private final long retryAfterMillis;

    public CircuitBreakerOpenException(String breakerName, long retryAfterMillis) {
        super("Circuit breaker '" + breakerName + "' is open; retry in "
                + retryAfterMillis + "ms");
        this.breakerName = breakerName;
        this.retryAfterMillis = retryAfterMillis;
    }

    public String breakerName() {
        return breakerName;
    }

    public long retryAfterMillis() {
        return retryAfterMillis;
    }
}
