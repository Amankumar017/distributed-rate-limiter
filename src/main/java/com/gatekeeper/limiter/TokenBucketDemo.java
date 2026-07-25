package com.gatekeeper.limiter;

/**
 * Throwaway harness that makes the token bucket's behaviour visible.
 * Run it with: mvnw.cmd -q compile exec:java
 */
public class TokenBucketDemo {

    public static void main(String[] args) throws InterruptedException {
        // Capacity 5, refilling 2 tokens per second.
        RateLimiter limiter = new TokenBucket(5, 2);

        System.out.println("Algorithm: " + limiter.name());
        System.out.println("\n--- Burst of 8 requests with no delay ---");
        for (int i = 1; i <= 8; i++) {
            boolean allowed = limiter.tryConsume();
            System.out.printf("request %d -> %s%n", i, allowed ? "ALLOWED (200)" : "REJECTED (429)");
        }

        System.out.println("\n--- Sleeping 2 seconds so tokens drip back ---");
        Thread.sleep(2000);

        System.out.println("\n--- 5 more requests ---");
        for (int i = 9; i <= 13; i++) {
            boolean allowed = limiter.tryConsume();
            System.out.printf("request %d -> %s%n", i, allowed ? "ALLOWED (200)" : "REJECTED (429)");
        }
    }
}
