package com.gatekeeper.resilience;

import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Retries a call a bounded number of times, waiting a jittered exponential
 * backoff between attempts.
 *
 * ORDERING WITH THE CIRCUIT BREAKER
 * This is intended to wrap the breaker — {@code retry(() -> breaker.execute(call))}
 * — not the other way round. With retry on the outside every attempt is recorded,
 * so the breaker learns from all of them and trips mid-sequence, and the
 * remaining retries are then rejected instantly instead of being sent to a
 * dependency already known to be down. With the breaker on the outside a single
 * logical request could hammer a dead upstream three times before the breaker
 * saw a single failure.
 *
 * A {@link CircuitBreakerOpenException} is therefore never retried: it means the
 * call was not attempted, and waiting to try again would only burn the caller's
 * thread while the breaker's cool-off runs.
 */
public class RetryPolicy {

    private static final Logger log = LoggerFactory.getLogger(RetryPolicy.class);

    private final int maxAttempts;
    private final Backoff backoff;

    public RetryPolicy(int maxAttempts, Backoff backoff) {
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be at least 1, got " + maxAttempts);
        }
        this.maxAttempts = maxAttempts;
        this.backoff = backoff;
    }

    /**
     * @param call        the operation, which must be safe to run more than once
     * @param description used in logs to identify what is being retried
     */
    public <T> T execute(Supplier<T> call, String description) {
        RuntimeException lastFailure = null;

        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            try {
                return call.get();
            } catch (CircuitBreakerOpenException e) {
                // Not a failure of the call — the call never happened. Retrying
                // would just wait out the breaker on the caller's thread.
                throw e;
            } catch (RuntimeException e) {
                lastFailure = e;
                boolean lastAttempt = attempt == maxAttempts - 1;
                if (lastAttempt) {
                    break;
                }
                sleep(backoff.delayMillis(attempt), description, attempt, e);
            }
        }
        throw lastFailure;
    }

    private void sleep(long delayMillis, String description, int attempt, RuntimeException cause) {
        log.debug("{} failed on attempt {}/{}, retrying in {}ms. Cause: {}",
                description, attempt + 1, maxAttempts, delayMillis, cause.toString());
        try {
            Thread.sleep(delayMillis);
        } catch (InterruptedException ie) {
            // Restore the flag rather than swallowing it: something is trying to
            // cancel this work, and callers up the stack need to see that.
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Retry of " + description + " was interrupted", ie);
        }
    }

    public int maxAttempts() {
        return maxAttempts;
    }
}
