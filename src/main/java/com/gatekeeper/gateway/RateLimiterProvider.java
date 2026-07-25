package com.gatekeeper.gateway;

import com.gatekeeper.limiter.RateLimiter;

/**
 * Supplies the limiter that governs a given client.
 *
 * This is the seam between local and distributed operation. The in-memory
 * provider keeps a bucket per client inside this JVM; the Redis provider keeps
 * it in a store every instance shares. The filter depends only on this
 * interface, so switching between them is a configuration change.
 */
public interface RateLimiterProvider {

    RateLimiter forClient(String clientId);

    /** Short identifier for the backing store, surfaced on the diagnostics endpoint. */
    String storeName();

    /**
     * Number of clients currently tracked, or -1 when the backing store does not
     * expose it cheaply. Redis would need a key scan, which is too expensive to
     * run per request.
     */
    default int trackedClients() {
        return -1;
    }
}
