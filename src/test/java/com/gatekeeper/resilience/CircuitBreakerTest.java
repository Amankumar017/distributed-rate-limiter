package com.gatekeeper.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class CircuitBreakerTest {

    /** Trips at 50% failures once 4 calls have been seen, opens for 200ms, needs 2 probes. */
    private CircuitBreaker breaker() {
        return new CircuitBreaker("test", 10, 4, 0.5, 200, 2);
    }

    private void drive(CircuitBreaker breaker, int calls, boolean failure) {
        for (int i = 0; i < calls; i++) {
            assertTrue(breaker.tryAcquire(), "expected the breaker to admit call " + i);
            if (failure) {
                breaker.recordFailure();
            } else {
                breaker.recordSuccess();
            }
        }
    }

    @Test
    @DisplayName("starts closed and admits calls")
    void startsClosed() {
        CircuitBreaker breaker = breaker();
        assertEquals(CircuitState.CLOSED, breaker.state());
        assertTrue(breaker.tryAcquire());
    }

    @Test
    @DisplayName("stays closed below the minimum call count, even at a 100% failure rate")
    void respectsMinimumCalls() {
        CircuitBreaker breaker = breaker();

        // 3 failures out of 3 is a 100% failure rate, but the sample is too
        // small to be meaningful. Without this floor a single early blip during
        // a deploy would take the route down.
        drive(breaker, 3, true);

        assertEquals(CircuitState.CLOSED, breaker.state());
    }

    @Test
    @DisplayName("opens once the failure rate crosses the threshold")
    void opensAtThreshold() {
        CircuitBreaker breaker = breaker();
        drive(breaker, 4, true);

        assertEquals(CircuitState.OPEN, breaker.state());
        assertFalse(breaker.tryAcquire(), "an open breaker must reject calls");
    }

    @Test
    @DisplayName("does not open when failures stay below the threshold")
    void staysClosedBelowThreshold() {
        CircuitBreaker breaker = breaker();

        // Successes first, then failures. The rate is evaluated after every
        // call, not at the end, so ordering matters: leading with 3 failures
        // would hit 3-of-4 (75%) on the fourth call and legitimately trip the
        // breaker before the successes ever arrived.
        drive(breaker, 7, false);
        drive(breaker, 3, true);

        // Peak rate reached is 3 of 10 = 30%, under the 50% threshold.
        assertEquals(CircuitState.CLOSED, breaker.state());
        assertEquals(0.3, breaker.failureRate(), 0.001);
    }

    @Test
    @DisplayName("evaluates the rate continuously, so an early cluster of failures trips it")
    void evaluatesRateAfterEveryCall() {
        CircuitBreaker breaker = breaker();

        // 3 failures then 1 success is 3-of-4 = 75%. A breaker that only checked
        // at the end of a window would let a dependency fail for far longer.
        drive(breaker, 3, true);
        assertEquals(CircuitState.CLOSED, breaker.state(), "below the 4-call minimum");

        assertTrue(breaker.tryAcquire());
        breaker.recordSuccess();

        assertEquals(CircuitState.OPEN, breaker.state());
    }

    @Test
    @DisplayName("moves to half-open after the cool-off and admits only the permitted probes")
    void movesToHalfOpenAndLimitsProbes() throws InterruptedException {
        CircuitBreaker breaker = breaker();
        drive(breaker, 4, true);
        assertEquals(CircuitState.OPEN, breaker.state());

        Thread.sleep(250);

        assertTrue(breaker.tryAcquire(), "first probe should be admitted");
        assertEquals(CircuitState.HALF_OPEN, breaker.state());
        assertTrue(breaker.tryAcquire(), "second probe should be admitted");

        // Letting everything through the moment the timer expires would hit a
        // still-fragile dependency with full production load.
        assertFalse(breaker.tryAcquire(), "a third probe must be rejected");
    }

    @Test
    @DisplayName("closes after the required probes succeed")
    void closesAfterSuccessfulProbes() throws InterruptedException {
        CircuitBreaker breaker = breaker();
        drive(breaker, 4, true);
        Thread.sleep(250);

        assertTrue(breaker.tryAcquire());
        breaker.recordSuccess();
        assertEquals(CircuitState.HALF_OPEN, breaker.state(), "one probe is not enough");

        assertTrue(breaker.tryAcquire());
        breaker.recordSuccess();

        assertEquals(CircuitState.CLOSED, breaker.state());
        assertEquals(0, breaker.recordedCalls(),
                "the window should reset: pre-outage results say nothing about health now");
    }

    @Test
    @DisplayName("reopens immediately if a probe fails")
    void reopensOnProbeFailure() throws InterruptedException {
        CircuitBreaker breaker = breaker();
        drive(breaker, 4, true);
        Thread.sleep(250);

        assertTrue(breaker.tryAcquire());
        breaker.recordFailure();

        assertEquals(CircuitState.OPEN, breaker.state());
        assertFalse(breaker.tryAcquire());
    }

    @Test
    @DisplayName("execute throws CircuitBreakerOpenException without invoking the call")
    void executeShortCircuits() {
        CircuitBreaker breaker = breaker();
        drive(breaker, 4, true);

        AtomicInteger invocations = new AtomicInteger();
        CircuitBreakerOpenException e = assertThrows(CircuitBreakerOpenException.class,
                () -> breaker.execute(invocations::incrementAndGet));

        // The whole point of the pattern: the dependency is not called at all.
        assertEquals(0, invocations.get(), "the guarded call must not run while open");
        assertEquals("test", e.breakerName());
        assertTrue(e.retryAfterMillis() > 0, "an open breaker should report when to retry");
    }

    @Test
    @DisplayName("execute records the outcome and propagates the original exception")
    void executeRecordsOutcomes() {
        CircuitBreaker breaker = breaker();

        for (int i = 0; i < 4; i++) {
            assertThrows(IllegalStateException.class, () -> breaker.execute(() -> {
                throw new IllegalStateException("upstream down");
            }));
        }
        assertEquals(CircuitState.OPEN, breaker.state());
    }

    @Test
    @DisplayName("rejects invalid configuration")
    void rejectsInvalidConfiguration() {
        assertThrows(IllegalArgumentException.class, () -> new CircuitBreaker("x", 0, 1, 0.5, 100, 1));
        assertThrows(IllegalArgumentException.class, () -> new CircuitBreaker("x", 65, 1, 0.5, 100, 1));
        assertThrows(IllegalArgumentException.class, () -> new CircuitBreaker("x", 10, 11, 0.5, 100, 1));
        assertThrows(IllegalArgumentException.class, () -> new CircuitBreaker("x", 10, 5, 0, 100, 1));
        assertThrows(IllegalArgumentException.class, () -> new CircuitBreaker("x", 10, 5, 1.5, 100, 1));
        assertThrows(IllegalArgumentException.class, () -> new CircuitBreaker("x", 10, 5, 0.5, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new CircuitBreaker("x", 10, 5, 0.5, 100, 0));
    }

    @Test
    @DisplayName("a 64-slot window does not break the shift arithmetic")
    void supportsMaximumWindowSize() {
        // 1L << 64 wraps to 1 in Java rather than overflowing to zero, so the
        // full-width mask needs its own case. This asserts it was handled.
        CircuitBreaker breaker = new CircuitBreaker("wide", 64, 64, 1.0, 100, 1);
        drive(breaker, 63, true);
        assertEquals(CircuitState.CLOSED, breaker.state(), "63 of 64 is below a 100% threshold");

        assertTrue(breaker.tryAcquire());
        breaker.recordFailure();
        assertEquals(CircuitState.OPEN, breaker.state());
    }

    @Test
    @DisplayName("admits exactly the permitted probes under concurrent access")
    void halfOpenProbeLimitHoldsUnderConcurrency() throws Exception {
        CircuitBreaker breaker = new CircuitBreaker("concurrent", 10, 4, 0.5, 100, 3);
        drive(breaker, 4, true);
        Thread.sleep(150);

        int threads = 20;
        AtomicInteger admitted = new AtomicInteger();
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch finishGate = new CountDownLatch(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);

        try {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    try {
                        startGate.await();
                        if (breaker.tryAcquire()) {
                            admitted.incrementAndGet();
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        finishGate.countDown();
                    }
                });
            }
            startGate.countDown();
            assertTrue(finishGate.await(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }

        // Without CAS on the permit counter, 20 threads racing the OPEN ->
        // HALF_OPEN transition would each grant themselves a probe and flood the
        // recovering dependency.
        assertEquals(3, admitted.get(), "exactly the permitted probes should be admitted");
    }
}
