package com.gatekeeper.config;

import com.gatekeeper.resilience.Backoff;
import com.gatekeeper.resilience.CircuitBreaker;
import com.gatekeeper.resilience.RetryPolicy;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * Wires the upstream HTTP client and the resilience primitives guarding it.
 */
@Configuration
public class ResilienceConfig {

    @Bean
    public CircuitBreaker upstreamCircuitBreaker(GatewayProperties properties) {
        return new CircuitBreaker(
                "upstream",
                properties.getWindowSize(),
                properties.getMinimumCalls(),
                properties.getFailureRateThreshold(),
                properties.getOpenDurationMillis(),
                properties.getHalfOpenProbes());
    }

    @Bean
    public RetryPolicy upstreamRetryPolicy(GatewayProperties properties) {
        return new RetryPolicy(
                properties.getMaxAttempts(),
                new Backoff(properties.getRetryBaseDelayMillis(),
                        properties.getRetryMaxDelayMillis()));
    }

    /**
     * HTTP client for upstream calls.
     *
     * The timeouts are the important part. A client with no read timeout waits
     * forever on a hung upstream, holding a request thread the whole time; enough
     * of those and the gateway's thread pool is exhausted by a dependency's
     * failure. Bounded timeouts also give the circuit breaker something to
     * observe — a call that never returns is never recorded as a failure, so the
     * breaker would never trip.
     */
    @Bean
    public RestClient upstreamRestClient(GatewayProperties properties) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofMillis(properties.getConnectTimeoutMillis()));
        requestFactory.setReadTimeout(Duration.ofMillis(properties.getReadTimeoutMillis()));
        // RestClient.builder() rather than the auto-configured RestClient.Builder,
        // which this starter set does not contribute. The trade is that Boot's
        // client customizers (observability, request logging) are not applied;
        // adding spring-boot-starter-restclient would bring them back.
        return RestClient.builder().requestFactory(requestFactory).build();
    }
}
