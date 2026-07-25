package com.gatekeeper.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class RetryAndBackoffTest {

    // --- Backoff ---

    @Test
    @DisplayName("the ceiling doubles per attempt until it reaches the cap")
    void ceilingGrowsExponentially() {
        Backoff backoff = new Backoff(100, 5000);

        // randomFraction of 1.0 yields the top of the interval, i.e. the ceiling.
        assertEquals(100, backoff.delayMillis(0, 1.0));
        assertEquals(200, backoff.delayMillis(1, 1.0));
        assertEquals(400, backoff.delayMillis(2, 1.0));
        assertEquals(800, backoff.delayMillis(3, 1.0));
    }

    @Test
    @DisplayName("the ceiling is capped, so waits cannot grow without bound")
    void ceilingIsCapped() {
        Backoff backoff = new Backoff(100, 1000);

        assertEquals(1000, backoff.delayMillis(10, 1.0));
        assertEquals(1000, backoff.delayMillis(30, 1.0));
    }

    @Test
    @DisplayName("a very high attempt number does not overflow the shift")
    void largeAttemptDoesNotOverflow() {
        Backoff backoff = new Backoff(100, 5000);

        // 1L << 64 wraps to 1 in Java rather than overflowing to zero, which
        // would silently shrink the ceiling instead of capping it.
        assertEquals(5000, backoff.delayMillis(64, 1.0));
        assertEquals(5000, backoff.delayMillis(1000, 1.0));
    }

    @Test
    @DisplayName("full jitter spreads delays across the whole interval")
    void jitterSpreadsDelays() {
        Backoff backoff = new Backoff(100, 5000);

        assertEquals(0, backoff.delayMillis(3, 0.0), "the interval starts at zero");
        assertEquals(400, backoff.delayMillis(3, 0.5), "half of the 800ms ceiling");

        // Real draws must stay inside the interval.
        Set<Long> observed = new HashSet<>();
        for (int i = 0; i < 200; i++) {
            long delay = backoff.delayMillis(3);
            assertTrue(delay >= 0 && delay <= 800, "delay out of range: " + delay);
            observed.add(delay);
        }
        // If every client waited the same interval they would retry in lockstep
        // and hit the recovering dependency as a coordinated spike.
        assertTrue(observed.size() > 50,
                "expected a wide spread of delays, got " + observed.size() + " distinct values");
    }

    @Test
    @DisplayName("rejects invalid configuration")
    void backoffRejectsInvalidConfiguration() {
        assertThrows(IllegalArgumentException.class, () -> new Backoff(0, 100));
        assertThrows(IllegalArgumentException.class, () -> new Backoff(100, 50));
        assertThrows(IllegalArgumentException.class, () -> new Backoff(10, 100).delayMillis(-1, 0.5));
    }

    // --- RetryPolicy ---

    @Test
    @DisplayName("returns the first successful result without retrying")
    void succeedsWithoutRetry() {
        RetryPolicy retry = new RetryPolicy(3, new Backoff(1, 5));
        AtomicInteger calls = new AtomicInteger();

        String result = retry.execute(() -> {
            calls.incrementAndGet();
            return "ok";
        }, "test call");

        assertEquals("ok", result);
        assertEquals(1, calls.get());
    }

    @Test
    @DisplayName("retries up to maxAttempts, then rethrows the last failure")
    void retriesThenRethrows() {
        RetryPolicy retry = new RetryPolicy(3, new Backoff(1, 5));
        AtomicInteger calls = new AtomicInteger();

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> retry.execute(() -> {
                    calls.incrementAndGet();
                    throw new IllegalStateException("attempt " + calls.get());
                }, "test call"));

        assertEquals(3, calls.get(), "maxAttempts counts the first call, not extra retries");
        assertEquals("attempt 3", e.getMessage(), "the last failure should surface");
    }

    @Test
    @DisplayName("stops as soon as an attempt succeeds")
    void stopsOnFirstSuccess() {
        RetryPolicy retry = new RetryPolicy(5, new Backoff(1, 5));
        AtomicInteger calls = new AtomicInteger();

        String result = retry.execute(() -> {
            if (calls.incrementAndGet() < 3) {
                throw new IllegalStateException("not yet");
            }
            return "recovered";
        }, "test call");

        assertEquals("recovered", result);
        assertEquals(3, calls.get());
    }

    @Test
    @DisplayName("does not retry when the circuit breaker rejected the call")
    void doesNotRetryOpenCircuit() {
        RetryPolicy retry = new RetryPolicy(5, new Backoff(1, 5));
        AtomicInteger calls = new AtomicInteger();

        assertThrows(CircuitBreakerOpenException.class, () -> retry.execute(() -> {
            calls.incrementAndGet();
            throw new CircuitBreakerOpenException("upstream", 5000);
        }, "test call"));

        // The call never reached the dependency, so retrying would only burn the
        // caller's thread waiting out the breaker's cool-off.
        assertEquals(1, calls.get(), "an open circuit must not be retried");
    }

    @Test
    @DisplayName("maxAttempts of 1 disables retrying")
    void singleAttemptDisablesRetry() {
        RetryPolicy retry = new RetryPolicy(1, new Backoff(1, 5));
        AtomicInteger calls = new AtomicInteger();

        assertThrows(IllegalStateException.class, () -> retry.execute(() -> {
            calls.incrementAndGet();
            throw new IllegalStateException("boom");
        }, "test call"));

        assertEquals(1, calls.get());
    }

    @Test
    @DisplayName("rejects invalid configuration")
    void retryRejectsInvalidConfiguration() {
        assertThrows(IllegalArgumentException.class, () -> new RetryPolicy(0, new Backoff(1, 5)));
    }
}
