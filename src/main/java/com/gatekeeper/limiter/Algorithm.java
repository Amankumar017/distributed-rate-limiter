package com.gatekeeper.limiter;

/**
 * Selects which rate limiting implementation the gateway uses.
 *
 * Each constant carries its own factory method, so adding an algorithm means
 * adding a constant here rather than editing a switch somewhere else. Binding
 * this enum to configuration is what makes the algorithm swappable without a
 * code change.
 */
public enum Algorithm {

    /** Lock-based token bucket. Predictable under heavy contention on one key. */
    LOCKED {
        @Override
        public RateLimiter create(long capacity, double refillPerSecond) {
            return new SynchronizedTokenBucket(capacity, refillPerSecond);
        }
    },

    /**
     * Lock-free token bucket. Preferred default: real traffic spreads across
     * many API keys, so contention per bucket is low and CAS avoids all lock
     * acquisition overhead.
     */
    LOCK_FREE {
        @Override
        public RateLimiter create(long capacity, double refillPerSecond) {
            return new LockFreeTokenBucket(capacity, refillPerSecond);
        }
    };

    public abstract RateLimiter create(long capacity, double refillPerSecond);
}
