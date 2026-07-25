package com.gatekeeper.limiter;

/**
 * A rate limiting strategy.
 *
 * Every algorithm we implement (token bucket, sliding window log, sliding
 * window counter) answers the same question: "may this request proceed?"
 * Coding against this interface is what lets us swap algorithms from config
 * without the calling code knowing which one is active.
 */
public interface RateLimiter {

    /**
     * Attempts to take {@code tokens} from the budget.
     *
     * @return true if the budget allowed it (request proceeds), false if the
     *         caller has exceeded their limit (request should be rejected
     *         with HTTP 429).
     */
    boolean tryConsume(long tokens);

    /** Convenience for the common case of a single request costing one token. */
    default boolean tryConsume() {
        return tryConsume(1);
    }

    /**
     * Tokens currently left in the budget, for the {@code X-RateLimit-Remaining}
     * response header. Advisory only: under concurrency the value can be stale
     * by the time the caller reads it.
     */
    long availableTokens();

    /**
     * Milliseconds until the most recent rejected request would have succeeded,
     * or -1 if this implementation cannot say.
     *
     * Implementations that compute the shortfall exactly override this; callers
     * fall back to deriving an estimate from the configured refill rate.
     */
    default long retryAfterMillis() {
        return -1;
    }

    /** Human-readable algorithm name, used in logs and response headers. */
    String name();
}
