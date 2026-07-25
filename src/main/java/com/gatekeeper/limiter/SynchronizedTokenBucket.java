package com.gatekeeper.limiter;

import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe token bucket guarded by an explicit lock.
 *
 * Only one thread at a time may run the read-modify-write sequence on the
 * token count, which removes the over-admission race in {@link TokenBucket}.
 *
 * We use {@link ReentrantLock} rather than a {@code synchronized} block for two
 * reasons that matter later: it supports {@code tryLock} with a timeout, so a
 * request can decline to wait rather than block a request thread indefinitely,
 * and it can be made fair. Under low contention the two perform identically —
 * modern JVMs bias-lock and inline {@code synchronized} very effectively.
 */
public class SynchronizedTokenBucket implements RateLimiter {

    private final long capacity;
    private final double tokensPerNanosecond;
    private final ReentrantLock lock = new ReentrantLock();

    private double availableTokens;
    private long lastRefillNanos;

    public SynchronizedTokenBucket(long capacity, double refillTokensPerSecond) {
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
        lock.lock();
        try {
            refill();
            if (availableTokens >= tokens) {
                availableTokens -= tokens;
                return true;
            }
            return false;
        } finally {
            // Unlocking in a finally block is mandatory: if anything above
            // throws, an un-released lock deadlocks every subsequent request.
            lock.unlock();
        }
    }

    private void refill() {
        long now = System.nanoTime();
        long elapsedNanos = now - lastRefillNanos;
        if (elapsedNanos <= 0) {
            return;
        }
        availableTokens = Math.min(capacity, availableTokens + elapsedNanos * tokensPerNanosecond);
        lastRefillNanos = now;
    }

    public long availableTokens() {
        lock.lock();
        try {
            refill();
            return (long) availableTokens;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public String name() {
        return "token-bucket-locked";
    }
}
