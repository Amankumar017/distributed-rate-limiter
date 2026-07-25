package com.gatekeeper.limiter;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongFunction;

/**
 * Compares the three token bucket implementations on correctness and throughput.
 *
 * The two measurements need different workloads, and conflating them hides the
 * bug:
 *
 * Correctness needs the offered load to sit close to the capacity, so that most
 * requests are contending on the admission path. A rejected request writes no
 * state, so a workload that is overwhelmingly rejections leaves almost no race
 * window and the unsynchronised bucket looks correct by accident.
 *
 * Throughput needs the opposite — capacity above the offered load, so every
 * request performs the full read-modify-write and we measure the contended
 * path rather than the early-exit path.
 */
public class RaceConditionDemo {

    private static final int THREADS = 10;

    private static final List<LongFunction<RateLimiter>> IMPLEMENTATIONS = List.of(
            capacity -> new TokenBucket(capacity, 1),
            capacity -> new SynchronizedTokenBucket(capacity, 1),
            capacity -> new LockFreeTokenBucket(capacity, 1));

    public static void main(String[] args) throws Exception {
        System.out.println("Cores available: " + Runtime.getRuntime().availableProcessors());
        correctness();
        throughput();
    }

    /**
     * Offered load is only twice the capacity, so roughly half of all requests
     * are contending to mutate the token count.
     */
    private static void correctness() throws Exception {
        final long capacity = 1_000;
        final int requestsPerThread = 200; // 10 x 200 = 2,000 offered against 1,000 capacity

        System.out.printf("%n=== CORRECTNESS ===%n");
        System.out.printf("capacity %,d | %d threads x %,d requests = %,d offered%n%n",
                capacity, THREADS, requestsPerThread, (long) THREADS * requestsPerThread);
        System.out.printf("%-28s %s%n", "IMPLEMENTATION", "ADMITTED PER RUN (expected 1,000)");
        System.out.println("-".repeat(76));

        for (LongFunction<RateLimiter> impl : IMPLEMENTATIONS) {
            StringBuilder runs = new StringBuilder();
            int worstLeak = 0;
            String name = impl.apply(capacity).name();

            // A data race is probabilistic. A single clean run proves nothing,
            // which is precisely why these bugs survive into production.
            for (int run = 0; run < 5; run++) {
                int admitted = drive(impl.apply(capacity), requestsPerThread);
                worstLeak = Math.max(worstLeak, admitted - (int) capacity);
                runs.append(String.format("%,7d", admitted));
            }
            System.out.printf("%-28s %s   %s%n", name, runs,
                    worstLeak > 0 ? "<-- LEAKED up to " + String.format("%,d", worstLeak) : "correct");
        }
    }

    /**
     * Capacity exceeds the offered load, so every request takes the full
     * read-modify-write path and we measure contention rather than early exit.
     */
    private static void throughput() throws Exception {
        final int requestsPerThread = 100_000;
        final long totalRequests = (long) THREADS * requestsPerThread;
        final long capacity = totalRequests * 2;

        System.out.printf("%n=== THROUGHPUT (every request admitted) ===%n");
        System.out.printf("capacity %,d | %d threads x %,d requests = %,d offered%n%n",
                capacity, THREADS, requestsPerThread, totalRequests);

        // The JVM interprets bytecode before the JIT compiler kicks in, so the
        // first few thousand calls run far slower than steady state. Measuring
        // without warming up reports the interpreter's speed, not the
        // application's.
        System.out.println("Warming up JVM...");
        for (LongFunction<RateLimiter> impl : IMPLEMENTATIONS) {
            for (int i = 0; i < 3; i++) {
                drive(impl.apply(capacity), 20_000);
            }
        }

        System.out.printf("%n%-28s %18s%n", "IMPLEMENTATION", "THROUGHPUT");
        System.out.println("-".repeat(76));

        for (LongFunction<RateLimiter> impl : IMPLEMENTATIONS) {
            RateLimiter limiter = impl.apply(capacity);
            long startNanos = System.nanoTime();
            drive(limiter, requestsPerThread);
            long elapsedNanos = System.nanoTime() - startNanos;

            long opsPerSecond = totalRequests * 1_000_000_000L / elapsedNanos;
            System.out.printf("%-28s %12s ops/s%n", limiter.name(), String.format("%,d", opsPerSecond));
        }
    }

    private static int drive(RateLimiter limiter, int requestsPerThread) throws Exception {
        AtomicInteger admitted = new AtomicInteger();
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch finishGate = new CountDownLatch(THREADS);

        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        for (int t = 0; t < THREADS; t++) {
            pool.submit(() -> {
                try {
                    // Park every thread here so they all start at the same
                    // instant. Staggered starts hide contention, and with it
                    // the bug we are trying to expose.
                    startGate.await();
                    int local = 0;
                    for (int i = 0; i < requestsPerThread; i++) {
                        if (limiter.tryConsume()) {
                            local++;
                        }
                    }
                    // One atomic add per thread instead of one per request, so
                    // the counter does not itself become the bottleneck.
                    admitted.addAndGet(local);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    finishGate.countDown();
                }
            });
        }

        startGate.countDown();
        finishGate.await();
        pool.shutdown();
        return admitted.get();
    }
}
