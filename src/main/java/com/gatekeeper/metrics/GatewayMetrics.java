package com.gatekeeper.metrics;

import com.gatekeeper.gateway.RateLimiterProvider;
import com.gatekeeper.resilience.CircuitBreaker;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/**
 * Publishes the gateway's own signals to Micrometer, which Actuator exposes in
 * Prometheus format at /actuator/prometheus.
 *
 * Framework metrics tell you the gateway is up. These tell you what it is
 * deciding: whether clients are being throttled, and whether an upstream has
 * been cut off. Those are the numbers an on-call engineer needs at 3am, and
 * neither is visible from request counts alone — a throttled client and a
 * healthy one both look like ordinary HTTP traffic on a latency dashboard.
 */
@Component
public class GatewayMetrics {

    private final Counter allowed;
    private final Counter rejected;

    public GatewayMetrics(MeterRegistry registry,
                          CircuitBreaker circuitBreaker,
                          RateLimiterProvider provider) {

        // Counters rather than one counter per client: tagging by client id
        // would create a new time series per API key, and unbounded tag
        // cardinality is the classic way to take down a Prometheus server.
        this.allowed = Counter.builder("gatekeeper.ratelimit.decisions")
                .description("Rate limit decisions made")
                .tag("outcome", "allowed")
                .register(registry);

        this.rejected = Counter.builder("gatekeeper.ratelimit.decisions")
                .description("Rate limit decisions made")
                .tag("outcome", "rejected")
                .register(registry);

        // Numeric so it can be graphed and alerted on: 0 closed, 1 half-open,
        // 2 open. An alert on "state > 0 for 1 minute" catches a cut-off
        // upstream without anyone reading logs.
        Gauge.builder("gatekeeper.circuit.state", circuitBreaker,
                        breaker -> switch (breaker.state()) {
                            case CLOSED -> 0;
                            case HALF_OPEN -> 1;
                            case OPEN -> 2;
                        })
                .description("Circuit breaker state: 0=closed, 1=half-open, 2=open")
                .tag("breaker", circuitBreaker.name())
                .register(registry);

        Gauge.builder("gatekeeper.circuit.failure.rate", circuitBreaker, CircuitBreaker::failureRate)
                .description("Failure rate over the breaker's current window")
                .tag("breaker", circuitBreaker.name())
                .register(registry);

        // Makes the in-memory provider's unbounded growth visible. Reports -1
        // for the Redis store, where counting keys would need a scan.
        Gauge.builder("gatekeeper.ratelimit.tracked.clients", provider,
                        RateLimiterProvider::trackedClients)
                .description("Clients held by the rate limit store, or -1 if not tracked")
                .tag("store", provider.storeName())
                .register(registry);
    }

    public void recordAllowed() {
        allowed.increment();
    }

    public void recordRejected() {
        rejected.increment();
    }
}
