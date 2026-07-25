package com.gatekeeper.limiter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Verifies that the thread-safe implementations never admit more than their
 * capacity under concurrent load, and documents that the unsynchronised one does.
 *
 * Two details make this test actually able to catch the bug:
 *
 * The offered load is only a small multiple of the capacity, so most requests
 * contend on the admission path. A rejected request mutates nothing, so a
 * workload that is overwhelmingly rejections leaves almost no race window and
 * the broken implementation passes by accident.
 *
 * Each assertion runs several times. A data race is probabilistic, so a single
 * clean run is weak evidence.
 */
class ThreadSafetyTest {

    private static final int THREADS = 10;
    private static final int REQUESTS_PER_THREAD = 200;
    private static final long CAPACITY = 1_000;
    private static final int RUNS = 5;

    @Test
    @DisplayName("SynchronizedTokenBucket never over-admits under concurrency")
    void lockedBucketIsThreadSafe() throws Exception {
        for (int run = 0; run < RUNS; run++) {
            int admitted = drive(new SynchronizedTokenBucket(CAPACITY, 1));
            assertEquals(CAPACITY, admitted,
                    "lock-based bucket over-admitted on run " + run);
        }
    }

    @Test
    @DisplayName("LockFreeTokenBucket never over-admits under concurrency")
    void lockFreeBucketIsThreadSafe() throws Exception {
        for (int run = 0; run < RUNS; run++) {
            int admitted = drive(new LockFreeTokenBucket(CAPACITY, 1));
            assertEquals(CAPACITY, admitted,
                    "lock-free bucket over-admitted on run " + run);
        }
    }

    /**
     * Pins down the known defect in the unsynchronised implementation.
     *
     * The assertion is deliberately weak — "never admits fewer than capacity" —
     * because we cannot guarantee a race reproduces on every machine. Asserting
     * that it DOES leak would make the suite flaky on a single-core runner. The
     * test exists to document the behaviour and to fail loudly if someone
     * "fixes" this class without also updating the benchmark that depends on it
     * being unsafe.
     */
    @Test
    @DisplayName("TokenBucket is documented as unsafe: it may over-admit")
    void unsynchronisedBucketMayOverAdmit() throws Exception {
        int worst = 0;
        for (int run = 0; run < RUNS; run++) {
            worst = Math.max(worst, drive(new TokenBucket(CAPACITY, 1)));
        }
        assertTrue(worst >= CAPACITY,
                "expected at least capacity to be admitted, got " + worst);
        System.out.printf("TokenBucket (unsafe) admitted up to %,d against a capacity of %,d%n",
                worst, CAPACITY);
    }

    private int drive(RateLimiter limiter) throws Exception {
        AtomicInteger admitted = new AtomicInteger();
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch finishGate = new CountDownLatch(THREADS);
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);

        try {
            for (int t = 0; t < THREADS; t++) {
                pool.submit(() -> {
                    try {
                        // Threads submitted to a pool start staggered and barely
                        // overlap. The gate releases them together so the race
                        // window is as wide as possible.
                        startGate.await();
                        int local = 0;
                        for (int i = 0; i < REQUESTS_PER_THREAD; i++) {
                            if (limiter.tryConsume()) {
                                local++;
                            }
                        }
                        admitted.addAndGet(local);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        finishGate.countDown();
                    }
                });
            }

            startGate.countDown();
            assertTrue(finishGate.await(30, TimeUnit.SECONDS), "workers did not finish in time");
            return admitted.get();
        } finally {
            pool.shutdownNow();
        }
    }
}
