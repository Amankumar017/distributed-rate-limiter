package com.gatekeeper.resilience;

/** Which phase of the circuit breaker lifecycle a breaker is in. */
public enum CircuitState {

    /** Calls flow through. Outcomes are recorded to decide whether to trip. */
    CLOSED,

    /**
     * Calls are rejected immediately without touching the upstream.
     *
     * This is the point of the pattern: once a dependency is known to be
     * failing, continuing to call it wastes threads on requests that will time
     * out anyway, and denies the dependency the idle time it needs to recover.
     */
    OPEN,

    /**
     * A limited number of probe calls are allowed through to test recovery.
     *
     * Without this phase a breaker would have to choose between reopening the
     * floodgates blindly and staying open forever.
     */
    HALF_OPEN
}
