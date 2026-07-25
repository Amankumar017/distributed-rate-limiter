package com.gatekeeper.resilience;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Count-based circuit breaker.
 *
 * Tracks the outcome of recent calls to a dependency. Once the failure rate over
 * that window crosses a threshold the breaker opens and subsequent calls are
 * rejected immediately rather than sent to a dependency already known to be
 * failing. After a cool-off it admits a few probes; if they succeed it closes,
 * and if any fails it opens again.
 *
 * WHY THIS MATTERS
 * A failing dependency is worse than a missing one. Calls to it occupy request
 * threads until they time out, so a slow upstream drains the caller's thread
 * pool and takes the caller down too — the cascading failure that turns one
 * broken service into a broken system. Failing fast bounds the damage and gives
 * the dependency the idle time it needs to recover.
 *
 * THREAD SAFETY
 * All state lives in one immutable {@link Snapshot} behind an
 * {@link AtomicReference}, updated by compare-and-swap. Contention here is
 * genuinely low — one breaker per upstream, and the critical section is a
 * handful of arithmetic operations — which is exactly the shape where CAS beats
 * a lock.
 */
public class CircuitBreaker {

    private static final Logger log = LoggerFactory.getLogger(CircuitBreaker.class);

    /** A long holds the window, so 64 calls is the hard ceiling. */
    public static final int MAX_WINDOW_SIZE = Long.SIZE;

    /**
     * Immutable view of the breaker.
     *
     * @param status            current phase
     * @param outcomes          bit i is the i-th most recent call; 1 means failure
     * @param recordedCalls     how many window slots are filled, capped at windowSize
     * @param transitionedAtNanos when the current status began
     * @param halfOpenSuccesses  probes that have succeeded since entering HALF_OPEN
     * @param halfOpenPermits    probes already admitted since entering HALF_OPEN
     */
    private record Snapshot(CircuitState status,
                            long outcomes,
                            int recordedCalls,
                            long transitionedAtNanos,
                            int halfOpenSuccesses,
                            int halfOpenPermits) {}

    private final String name;
    private final int windowSize;
    private final long windowMask;
    private final int minimumCalls;
    private final double failureRateThreshold;
    private final long openDurationNanos;
    private final int halfOpenProbes;

    private final AtomicReference<Snapshot> snapshot;

    public CircuitBreaker(String name,
                          int windowSize,
                          int minimumCalls,
                          double failureRateThreshold,
                          long openDurationMillis,
                          int halfOpenProbes) {

        if (windowSize < 1 || windowSize > MAX_WINDOW_SIZE) {
            throw new IllegalArgumentException(
                    "windowSize must be between 1 and " + MAX_WINDOW_SIZE + ", got " + windowSize);
        }
        if (minimumCalls < 1 || minimumCalls > windowSize) {
            throw new IllegalArgumentException(
                    "minimumCalls must be between 1 and windowSize, got " + minimumCalls);
        }
        if (failureRateThreshold <= 0 || failureRateThreshold > 1) {
            throw new IllegalArgumentException(
                    "failureRateThreshold must be in (0, 1], got " + failureRateThreshold);
        }
        if (openDurationMillis < 1) {
            throw new IllegalArgumentException(
                    "openDurationMillis must be positive, got " + openDurationMillis);
        }
        if (halfOpenProbes < 1) {
            throw new IllegalArgumentException(
                    "halfOpenProbes must be positive, got " + halfOpenProbes);
        }

        this.name = name;
        this.windowSize = windowSize;
        // Shifting by 64 is undefined in Java (it wraps to a shift of 0), so the
        // full-width case needs its own mask.
        this.windowMask = windowSize == MAX_WINDOW_SIZE ? -1L : (1L << windowSize) - 1;
        this.minimumCalls = minimumCalls;
        this.failureRateThreshold = failureRateThreshold;
        this.openDurationNanos = openDurationMillis * 1_000_000L;
        this.halfOpenProbes = halfOpenProbes;
        this.snapshot = new AtomicReference<>(
                new Snapshot(CircuitState.CLOSED, 0L, 0, System.nanoTime(), 0, 0));
    }

    /**
     * Asks permission to call the dependency.
     *
     * @return true if the call may proceed. A true result obliges the caller to
     *         report the outcome via {@link #recordSuccess()} or
     *         {@link #recordFailure()}, otherwise the window never advances and
     *         a HALF_OPEN breaker never resolves.
     */
    public boolean tryAcquire() {
        while (true) {
            Snapshot current = snapshot.get();

            switch (current.status()) {
                case CLOSED -> {
                    return true;
                }
                case HALF_OPEN -> {
                    // Admit a bounded number of probes. Letting everything
                    // through would hit a still-fragile dependency with full
                    // production load the instant the timer expired.
                    if (current.halfOpenPermits() >= halfOpenProbes) {
                        return false;
                    }
                    Snapshot next = new Snapshot(
                            CircuitState.HALF_OPEN,
                            current.outcomes(),
                            current.recordedCalls(),
                            current.transitionedAtNanos(),
                            current.halfOpenSuccesses(),
                            current.halfOpenPermits() + 1);
                    if (snapshot.compareAndSet(current, next)) {
                        return true;
                    }
                }
                case OPEN -> {
                    if (System.nanoTime() - current.transitionedAtNanos() < openDurationNanos) {
                        return false;
                    }
                    // Cool-off elapsed: move to HALF_OPEN and take the first
                    // probe permit in the same swap, so exactly one thread wins
                    // the transition.
                    Snapshot next = new Snapshot(
                            CircuitState.HALF_OPEN,
                            current.outcomes(),
                            current.recordedCalls(),
                            System.nanoTime(),
                            0,
                            1);
                    if (snapshot.compareAndSet(current, next)) {
                        log.info("Circuit breaker '{}' OPEN -> HALF_OPEN, admitting {} probe(s)",
                                name, halfOpenProbes);
                        return true;
                    }
                }
            }
        }
    }

    public void recordSuccess() {
        record(false);
    }

    public void recordFailure() {
        record(true);
    }

    private void record(boolean failure) {
        while (true) {
            Snapshot current = snapshot.get();
            Snapshot next = switch (current.status()) {
                case HALF_OPEN -> afterProbe(current, failure);
                case CLOSED -> afterClosedCall(current, failure);
                // A result arriving while OPEN belongs to a call that started
                // before the breaker tripped. It describes a state we have
                // already left, so it is discarded rather than allowed to
                // pollute the fresh window.
                case OPEN -> current;
            };

            if (next == current || snapshot.compareAndSet(current, next)) {
                return;
            }
        }
    }

    private Snapshot afterProbe(Snapshot current, boolean failure) {
        if (failure) {
            log.info("Circuit breaker '{}' HALF_OPEN -> OPEN (probe failed)", name);
            return openedFrom(current);
        }
        int successes = current.halfOpenSuccesses() + 1;
        if (successes >= halfOpenProbes) {
            log.info("Circuit breaker '{}' HALF_OPEN -> CLOSED ({} probes succeeded)",
                    name, successes);
            // Reset the window: outcomes recorded before the outage say nothing
            // about the dependency's health now.
            return new Snapshot(CircuitState.CLOSED, 0L, 0, System.nanoTime(), 0, 0);
        }
        return new Snapshot(CircuitState.HALF_OPEN, current.outcomes(), current.recordedCalls(),
                current.transitionedAtNanos(), successes, current.halfOpenPermits());
    }

    private Snapshot afterClosedCall(Snapshot current, boolean failure) {
        long outcomes = ((current.outcomes() << 1) | (failure ? 1L : 0L)) & windowMask;
        int recorded = Math.min(current.recordedCalls() + 1, windowSize);

        // The minimum-calls floor stops a single early failure from tripping the
        // breaker on a 100% failure rate over a sample of one.
        if (recorded >= minimumCalls) {
            double failureRate = (double) Long.bitCount(outcomes) / recorded;
            if (failureRate >= failureRateThreshold) {
                log.warn("Circuit breaker '{}' CLOSED -> OPEN (failure rate {}% over {} calls)",
                        name, Math.round(failureRate * 100), recorded);
                return new Snapshot(CircuitState.OPEN, outcomes, recorded,
                        System.nanoTime(), 0, 0);
            }
        }
        return new Snapshot(CircuitState.CLOSED, outcomes, recorded,
                current.transitionedAtNanos(), 0, 0);
    }

    private Snapshot openedFrom(Snapshot current) {
        return new Snapshot(CircuitState.OPEN, current.outcomes(), current.recordedCalls(),
                System.nanoTime(), 0, 0);
    }

    /**
     * Runs {@code call} through the breaker.
     *
     * @throws CircuitBreakerOpenException if the breaker rejected the call
     */
    public <T> T execute(Supplier<T> call) {
        if (!tryAcquire()) {
            throw new CircuitBreakerOpenException(name, retryAfterMillis());
        }
        try {
            T result = call.get();
            recordSuccess();
            return result;
        } catch (RuntimeException e) {
            recordFailure();
            throw e;
        }
    }

    public CircuitState state() {
        return snapshot.get().status();
    }

    /** Milliseconds until an open breaker will admit a probe; 0 when not open. */
    public long retryAfterMillis() {
        Snapshot current = snapshot.get();
        if (current.status() != CircuitState.OPEN) {
            return 0;
        }
        long remaining = openDurationNanos - (System.nanoTime() - current.transitionedAtNanos());
        return Math.max(0, remaining / 1_000_000L);
    }

    /** Failure rate over the current window, in [0, 1]. */
    public double failureRate() {
        Snapshot current = snapshot.get();
        if (current.recordedCalls() == 0) {
            return 0;
        }
        return (double) Long.bitCount(current.outcomes()) / current.recordedCalls();
    }

    public int recordedCalls() {
        return snapshot.get().recordedCalls();
    }

    public String name() {
        return name;
    }
}
