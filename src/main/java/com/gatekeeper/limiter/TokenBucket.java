package com.gatekeeper.limiter;

/**
 * Token bucket rate limiter.
 *
 * The mental model: a bucket holds up to {@code capacity} tokens. Tokens drip
 * back in at a steady {@code refillTokensPerSecond}. Each request removes one
 * token; if the bucket is empty the request is rejected.
 *
 * The property that makes this algorithm popular is that it permits bursts —
 * a client idle for a while accumulates a full bucket and can spend it all at
 * once — while still bounding the long-run average rate to the refill rate.
 *
 * NOTE: this implementation is deliberately NOT thread-safe. Stage 2 proves
 * that with a failing test before fixing it.
 */
public class TokenBucket implements RateLimiter {

    private final long capacity;
    private final double tokensPerNanosecond;

    private double availableTokens;
    private long lastRefillNanos;

    public TokenBucket(long capacity, double refillTokensPerSecond) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be positive, got " + capacity);
        }
        if (refillTokensPerSecond <= 0) {
            throw new IllegalArgumentException(
                    "refillTokensPerSecond must be positive, got " + refillTokensPerSecond);
        }
        this.capacity = capacity;
        this.tokensPerNanosecond = refillTokensPerSecond / 1_000_000_000.0;
        this.availableTokens = capacity;
        this.lastRefillNanos = System.nanoTime();
    }

    @Override
    public boolean tryConsume(long tokens) {
        if (tokens <= 0) {
            throw new IllegalArgumentException("tokens must be positive, got " + tokens);
        }
        refill();
        if (availableTokens >= tokens) {
            availableTokens -= tokens;
            return true;
        }
        return false;
    }

    /**
     * Adds however many tokens have accrued since the last call.
     *
     * We refill lazily on read rather than from a background timer thread.
     * One thread per bucket would not survive millions of API keys, and the
     * arithmetic here gives an identical result for a fraction of the cost.
     */
    private void refill() {
        long now = System.nanoTime();
        long elapsedNanos = now - lastRefillNanos;
        if (elapsedNanos <= 0) {
            return;
        }
        availableTokens = Math.min(capacity, availableTokens + elapsedNanos * tokensPerNanosecond);
        lastRefillNanos = now;
    }

    /** Exposed for tests and for the {@code X-RateLimit-Remaining} response header. */
    public long availableTokens() {
        refill();
        return (long) availableTokens;
    }

    @Override
    public String name() {
        return "token-bucket";
    }
}
