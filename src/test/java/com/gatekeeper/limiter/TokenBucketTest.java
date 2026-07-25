package com.gatekeeper.limiter;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Behavioural tests that every {@link RateLimiter} implementation must satisfy.
 *
 * Running the same suite against each implementation is the payoff of coding to
 * an interface: a new algorithm inherits the whole contract test for free, and
 * any behavioural drift between implementations shows up immediately.
 */
class TokenBucketTest {

    /**
     * Feeds each implementation into every {@code @ParameterizedTest} below.
     * Suppliers rather than instances, so each test gets a fresh bucket.
     */
    static Stream<Arguments> implementations() {
        return Stream.of(
                Arguments.of("TokenBucket", (LimiterFactory) TokenBucket::new),
                Arguments.of("SynchronizedTokenBucket", (LimiterFactory) SynchronizedTokenBucket::new),
                Arguments.of("LockFreeTokenBucket", (LimiterFactory) LockFreeTokenBucket::new));
    }

    @FunctionalInterface
    interface LimiterFactory {
        RateLimiter create(long capacity, double refillPerSecond);
    }

    @ParameterizedTest(name = "{0} admits exactly its capacity in a burst")
    @MethodSource("implementations")
    void admitsExactlyCapacityInABurst(String name, LimiterFactory factory) {
        // Refill of 1/sec is slow enough to be negligible across a tight loop.
        RateLimiter limiter = factory.create(5, 1);

        int admitted = 0;
        for (int i = 0; i < 20; i++) {
            if (limiter.tryConsume()) {
                admitted++;
            }
        }

        assertEquals(5, admitted, name + " should admit exactly its capacity");
    }

    @ParameterizedTest(name = "{0} refills over time")
    @MethodSource("implementations")
    void refillsOverTime(String name, LimiterFactory factory) throws InterruptedException {
        RateLimiter limiter = factory.create(2, 10); // 10 tokens/sec => 100ms per token

        assertTrue(limiter.tryConsume(), "first request should be admitted");
        assertTrue(limiter.tryConsume(), "second request should be admitted");
        assertFalse(limiter.tryConsume(), name + " should be empty after its capacity is spent");

        Thread.sleep(250); // enough for at least two tokens at 10/sec

        assertTrue(limiter.tryConsume(), name + " should admit again once tokens have refilled");
    }

    @ParameterizedTest(name = "{0} never exceeds capacity while idle")
    @MethodSource("implementations")
    void doesNotAccumulateBeyondCapacity(String name, LimiterFactory factory)
            throws InterruptedException {
        RateLimiter limiter = factory.create(3, 100); // would accrue 10 tokens in 100ms if uncapped

        Thread.sleep(100);

        int admitted = 0;
        for (int i = 0; i < 10; i++) {
            if (limiter.tryConsume()) {
                admitted++;
            }
        }

        // A bucket that accumulated without a cap would let a client bank
        // unlimited quota by idling, defeating the limit entirely.
        assertTrue(admitted <= 4,
                name + " must cap accumulation at capacity, but admitted " + admitted);
    }

    @ParameterizedTest(name = "{0} rejects invalid construction")
    @MethodSource("implementations")
    void rejectsInvalidConstruction(String name, LimiterFactory factory) {
        assertAll(
                () -> assertThrows(IllegalArgumentException.class, () -> factory.create(0, 1),
                        name + " should reject zero capacity"),
                () -> assertThrows(IllegalArgumentException.class, () -> factory.create(-1, 1),
                        name + " should reject negative capacity"),
                () -> assertThrows(IllegalArgumentException.class, () -> factory.create(1, 0),
                        name + " should reject zero refill rate"));
    }

    @ParameterizedTest(name = "{0} rejects a non-positive token request")
    @MethodSource("implementations")
    void rejectsNonPositiveTokenRequest(String name, LimiterFactory factory) {
        RateLimiter limiter = factory.create(5, 1);
        assertThrows(IllegalArgumentException.class, () -> limiter.tryConsume(0));
        assertThrows(IllegalArgumentException.class, () -> limiter.tryConsume(-3));
    }

    @Test
    @DisplayName("a multi-token request costs its full weight")
    void multiTokenRequestCostsItsWeight() {
        RateLimiter limiter = new LockFreeTokenBucket(10, 1);

        assertTrue(limiter.tryConsume(7), "7 of 10 tokens should be available");
        assertFalse(limiter.tryConsume(5), "only 3 tokens should remain");
        assertTrue(limiter.tryConsume(3), "the remaining 3 should be consumable");
    }

    @Test
    @DisplayName("the algorithm enum builds the implementation it names")
    void algorithmEnumBuildsTheRightImplementation() {
        assertEquals("token-bucket-locked", Algorithm.LOCKED.create(5, 1).name());
        assertEquals("token-bucket-lockfree", Algorithm.LOCK_FREE.create(5, 1).name());
    }
}
