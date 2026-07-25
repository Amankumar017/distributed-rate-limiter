package com.gatekeeper.loadtest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Closed-loop load generator for the gateway.
 *
 * WHY VIRTUAL THREADS
 * A load generator is almost entirely blocked on socket reads. With platform
 * threads, 2,000 concurrent connections means 2,000 OS threads at roughly 1 MB
 * of stack each — about 2 GB of memory doing nothing but waiting, plus the
 * scheduler overhead of context switching between them. Virtual threads are
 * heap-allocated and unmount from their carrier thread while blocked, so the
 * same workload costs kilobytes and the JVM multiplexes them over a handful of
 * carriers. This is exactly the workload Project Loom was built for.
 *
 * WHY NOT JUST USE K6 OR GATLING
 * For serious benchmarking, do. They handle coordinated omission, distributed
 * generation and richer reporting. This exists so the project measures itself
 * with no external tooling, and because virtual threads make it about fifty
 * lines.
 *
 * Usage:
 *   java -cp target/classes com.gatekeeper.loadtest.LoadTest [url] [concurrency] [seconds] [keys]
 */
public class LoadTest {

    private static final int MAX_SAMPLES = 4_000_000;

    public static void main(String[] args) throws Exception {
        String url = args.length > 0 ? args[0] : "http://localhost:8080/api/hello";
        int concurrency = args.length > 1 ? Integer.parseInt(args[1]) : 200;
        int seconds = args.length > 2 ? Integer.parseInt(args[2]) : 20;
        int distinctKeys = args.length > 3 ? Integer.parseInt(args[3]) : 50;

        System.out.printf("Target      : %s%n", url);
        System.out.printf("Concurrency : %,d virtual threads%n", concurrency);
        System.out.printf("Duration    : %ds%n", seconds);
        System.out.printf("Client keys : %,d%n", distinctKeys);
        System.out.printf("Cores       : %d%n%n", Runtime.getRuntime().availableProcessors());

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .version(HttpClient.Version.HTTP_1_1)
                .build();

        // Warm up so the measured run reports steady-state performance rather
        // than the interpreter's. The JIT compiles hot paths only after a few
        // thousand invocations.
        System.out.println("Warming up for 5s...");
        runPhase(client, url, Math.min(concurrency, 50), 5, distinctKeys, false);

        System.out.printf("Measuring for %ds...%n%n", seconds);
        Result result = runPhase(client, url, concurrency, seconds, distinctKeys, true);
        result.print();
    }

    private record Result(long[] latenciesMicros,
                          int sampleCount,
                          long elapsedNanos,
                          Map<Integer, AtomicInteger> statusCounts,
                          AtomicInteger errors) {

        void print() {
            long[] sorted = Arrays.copyOf(latenciesMicros, sampleCount);
            Arrays.sort(sorted);

            double elapsedSeconds = elapsedNanos / 1_000_000_000.0;
            long throughput = (long) (sampleCount / elapsedSeconds);

            System.out.println("=".repeat(58));
            System.out.printf("Requests completed : %,d in %.1fs%n", sampleCount, elapsedSeconds);
            System.out.printf("Throughput         : %,d req/s%n", throughput);
            System.out.printf("Transport errors   : %,d%n%n", errors.get());

            System.out.println("Latency");
            System.out.printf("  min   : %8.2f ms%n", micros(sorted, 0));
            System.out.printf("  p50   : %8.2f ms%n", percentile(sorted, 50));
            System.out.printf("  p95   : %8.2f ms%n", percentile(sorted, 95));
            System.out.printf("  p99   : %8.2f ms%n", percentile(sorted, 99));
            System.out.printf("  p99.9 : %8.2f ms%n", percentile(sorted, 99.9));
            System.out.printf("  max   : %8.2f ms%n%n", micros(sorted, sorted.length - 1));

            System.out.println("Status codes");
            statusCounts.entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(e -> System.out.printf("  %d : %,d (%.1f%%)%n",
                            e.getKey(), e.getValue().get(),
                            100.0 * e.getValue().get() / sampleCount));
            System.out.println("=".repeat(58));
        }

        private static double micros(long[] sorted, int index) {
            return sorted.length == 0 ? 0 : sorted[index] / 1000.0;
        }

        private static double percentile(long[] sorted, double p) {
            if (sorted.length == 0) {
                return 0;
            }
            int index = (int) Math.ceil(p / 100.0 * sorted.length) - 1;
            return sorted[Math.clamp(index, 0, sorted.length - 1)] / 1000.0;
        }
    }

    private static Result runPhase(HttpClient client, String url, int concurrency,
                                   int seconds, int distinctKeys, boolean measure)
            throws InterruptedException {

        long[] latencies = new long[MAX_SAMPLES];
        AtomicInteger sampleIndex = new AtomicInteger();
        AtomicInteger errors = new AtomicInteger();
        Map<Integer, AtomicInteger> statusCounts = new ConcurrentHashMap<>();

        AtomicBoolean running = new AtomicBoolean(true);
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(concurrency);
        AtomicLong startNanos = new AtomicLong();

        // One virtual thread per simulated client. With platform threads this
        // line is what would make high concurrency expensive.
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < concurrency; i++) {
                final int workerId = i;
                pool.submit(() -> {
                    try {
                        startGate.await();
                        // Spread workers across client keys so the run exercises
                        // many buckets, as real traffic would, rather than
                        // concentrating all contention on one.
                        String apiKey = "load-" + (workerId % distinctKeys);
                        HttpRequest request = HttpRequest.newBuilder()
                                .uri(URI.create(url))
                                .header("X-API-Key", apiKey)
                                .timeout(Duration.ofSeconds(10))
                                .GET()
                                .build();

                        while (running.get()) {
                            long requestStart = System.nanoTime();
                            try {
                                HttpResponse<Void> response =
                                        client.send(request, HttpResponse.BodyHandlers.discarding());
                                long elapsedMicros = (System.nanoTime() - requestStart) / 1000;

                                if (measure) {
                                    int index = sampleIndex.getAndIncrement();
                                    if (index < MAX_SAMPLES) {
                                        latencies[index] = elapsedMicros;
                                    }
                                    statusCounts
                                            .computeIfAbsent(response.statusCode(),
                                                    k -> new AtomicInteger())
                                            .incrementAndGet();
                                }
                            } catch (Exception e) {
                                if (measure) {
                                    errors.incrementAndGet();
                                }
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        finished.countDown();
                    }
                });
            }

            startNanos.set(System.nanoTime());
            startGate.countDown();
            Thread.sleep(seconds * 1000L);
            running.set(false);
            finished.await();
        }

        long elapsed = System.nanoTime() - startNanos.get();
        return new Result(latencies, Math.min(sampleIndex.get(), MAX_SAMPLES),
                elapsed, statusCounts, errors);
    }
}
