package com.gatekeeper.limiter;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Thread-safe token bucket with no locks, using compare-and-swap.
 *
 * All mutable state lives in a single immutable {@link State} object behind an
 * {@link AtomicReference}. A request reads the current state, computes the state
 * it wants, and swaps it in only if nothing changed underneath — otherwise it
 * discards its work and retries. Correctness comes from that conditional swap
 * rather than from excluding other threads.
 *
 * The trade against {@link SynchronizedTokenBucket}: no thread ever blocks or
 * gets descheduled, which wins under high contention on many cores, but losing
 * threads burn CPU re-doing work. A lock is the better choice when the critical
 * section is long; CAS wins when it is a handful of arithmetic operations, as
 * it is here.
 */
public class LockFreeTokenBucket implements RateLimiter {

    /**
     * Immutable snapshot of the bucket. A record gives us a final, value-like
     * type for free — the compiler generates the constructor, accessors,
     * equals, hashCode and toString.
     *
     * Immutability is what makes the CAS safe: we never mutate a state another
     * thread might be reading, we replace it wholesale.
     */
    private record State(double tokens, long lastRefillNanos) {}

    private final long capacity;
    private final double tokensPerNanosecond;
    private final AtomicReference<State> state;

    public LockFreeTokenBucket(long capacity, double refillTokensPerSecond) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be positive, got " + capacity);
        }
        if (refillTokensPerSecond <= 0) {
            throw new IllegalArgumentException(
                    "refillTokensPerSecond must be positive, got " + refillTokensPerSecond);
        }
        this.capacity = capacity;
        this.tokensPerNanosecond = refillTokensPerSecond / 1_000_000_000.0;
        this.state = new AtomicReference<>(new State(capacity, System.nanoTime()));
    }

    @Override
    public boolean tryConsume(long tokens) {
        if (tokens <= 0) {
            throw new IllegalArgumentException("tokens must be positive, got " + tokens);
        }
        while (true) {
            State current = state.get();
            long now = System.nanoTime();

            long elapsedNanos = now - current.lastRefillNanos();
            double refilled = current.tokens();
            long refillStamp = current.lastRefillNanos();
            if (elapsedNanos > 0) {
                refilled = Math.min(capacity, refilled + elapsedNanos * tokensPerNanosecond);
                refillStamp = now;
            }

            if (refilled < tokens) {
                // Rejecting costs no state change, so there is nothing to swap.
                return false;
            }

            State next = new State(refilled - tokens, refillStamp);
            if (state.compareAndSet(current, next)) {
                return true;
            }
            // Another thread swapped first; our snapshot is stale. Loop and
            // recompute from the state that actually won.
        }
    }

    public long availableTokens() {
        State current = state.get();
        long elapsedNanos = System.nanoTime() - current.lastRefillNanos();
        double tokens = elapsedNanos > 0
                ? Math.min(capacity, current.tokens() + elapsedNanos * tokensPerNanosecond)
                : current.tokens();
        return (long) tokens;
    }

    @Override
    public String name() {
        return "token-bucket-lockfree";
    }
}
