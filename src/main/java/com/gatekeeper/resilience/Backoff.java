package com.gatekeeper.resilience;

import java.util.concurrent.ThreadLocalRandom;

/**
 * Exponential backoff with full jitter.
 *
 * WHY EXPONENTIAL
 * A dependency that just failed is usually overloaded. Retrying immediately, and
 * at the same rate, adds load precisely when it can least absorb it. Doubling
 * the wait between attempts gives it room to recover.
 *
 * WHY JITTER
 * This is the part that gets skipped, and it is the part that matters. Without
 * randomisation every client that failed at the same moment retries at the same
 * moment: 1s later, then 2s, then 4s. The retries stay synchronised, so instead
 * of a steady trickle the dependency is hit by sharp coordinated spikes — a
 * thundering herd that can keep it down indefinitely. Randomising each delay
 * spreads the same number of retries evenly over time.
 *
 * Full jitter — a uniform draw over the whole interval rather than a small
 * wobble around it — spreads load best. It is the variant AWS recommends after
 * measuring the alternatives.
 */
public final class Backoff {

    private final long baseDelayMillis;
    private final long maxDelayMillis;

    public Backoff(long baseDelayMillis, long maxDelayMillis) {
        if (baseDelayMillis < 1) {
            throw new IllegalArgumentException(
                    "baseDelayMillis must be positive, got " + baseDelayMillis);
        }
        if (maxDelayMillis < baseDelayMillis) {
            throw new IllegalArgumentException(
                    "maxDelayMillis must be at least baseDelayMillis, got " + maxDelayMillis);
        }
        this.baseDelayMillis = baseDelayMillis;
        this.maxDelayMillis = maxDelayMillis;
    }

    /**
     * Delay before the given attempt, where attempt 0 is the first retry.
     *
     * Returns a uniform random value in {@code [0, min(max, base * 2^attempt)]}.
     */
    public long delayMillis(int attempt) {
        return delayMillis(attempt, ThreadLocalRandom.current().nextDouble());
    }

    /**
     * Deterministic variant taking the random draw as a parameter, so tests can
     * assert the bounds without depending on a random outcome.
     *
     * @param randomFraction uniform value in [0, 1)
     */
    long delayMillis(int attempt, double randomFraction) {
        if (attempt < 0) {
            throw new IllegalArgumentException("attempt must be non-negative, got " + attempt);
        }
        // Cap the shift before it happens: 1L << 64 wraps to 1 in Java rather
        // than overflowing to zero, which would silently shrink the ceiling.
        long ceiling = attempt >= 62
                ? maxDelayMillis
                : Math.min(maxDelayMillis, baseDelayMillis << attempt);
        return (long) (randomFraction * ceiling);
    }

    public long baseDelayMillis() {
        return baseDelayMillis;
    }

    public long maxDelayMillis() {
        return maxDelayMillis;
    }
}
