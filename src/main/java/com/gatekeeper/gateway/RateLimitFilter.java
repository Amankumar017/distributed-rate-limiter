package com.gatekeeper.gateway;

import com.gatekeeper.config.RateLimitProperties;
import com.gatekeeper.limiter.RateLimiter;
import com.gatekeeper.metrics.GatewayMetrics;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

/**
 * Applies the rate limit to every inbound request before it reaches a controller.
 *
 * A servlet filter is the right layer for this. It runs ahead of Spring MVC's
 * dispatch, so a rejected request costs no controller invocation, no argument
 * binding and no database call — which is the entire point of shedding load
 * early.
 *
 * Ordered first so limiting happens before any other filter does real work.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RateLimitFilter extends OncePerRequestFilter {

    private static final String HEADER_LIMIT = "X-RateLimit-Limit";
    private static final String HEADER_REMAINING = "X-RateLimit-Remaining";
    private static final String HEADER_ALGORITHM = "X-RateLimit-Algorithm";

    private final RateLimiterProvider provider;
    private final ClientKeyResolver keyResolver;
    private final RateLimitProperties properties;
    private final ObjectMapper objectMapper;
    private final GatewayMetrics metrics;

    /**
     * Constructor injection. Spring supplies each dependency at startup, which
     * keeps the fields final, makes the dependencies obvious from the signature,
     * and lets a test construct the filter directly with stubs. Field injection
     * with {@code @Autowired} gives up all three.
     */
    public RateLimitFilter(RateLimiterProvider provider,
                           ClientKeyResolver keyResolver,
                           RateLimitProperties properties,
                           ObjectMapper objectMapper,
                           GatewayMetrics metrics) {
        this.provider = provider;
        this.keyResolver = keyResolver;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.metrics = metrics;
    }

    /**
     * Paths that bypass rate limiting.
     *
     * Actuator is exempt because throttling a health check would make an
     * orchestrator conclude a healthy instance is dead and restart it — turning
     * a traffic spike into an outage.
     *
     * /upstream is the simulated external service used by the routing demo. It
     * stands in for a system outside this gateway, so limiting it would be
     * limiting the wrong side of the boundary.
     */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return !properties.isEnabled()
                || uri.startsWith("/actuator")
                || uri.startsWith("/upstream");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {

        String clientId = keyResolver.resolve(request);
        RateLimiter limiter = provider.forClient(clientId);

        response.setHeader(HEADER_LIMIT, String.valueOf(properties.getCapacity()));
        response.setHeader(HEADER_ALGORITHM, limiter.name());

        if (limiter.tryConsume()) {
            metrics.recordAllowed();
            response.setHeader(HEADER_REMAINING, String.valueOf(limiter.availableTokens()));
            chain.doFilter(request, response);
            return;
        }

        metrics.recordRejected();
        reject(response, limiter, clientId);
    }

    private void reject(HttpServletResponse response, RateLimiter limiter, String clientId)
            throws IOException {

        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setHeader(HEADER_REMAINING, "0");
        response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds(limiter)));
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);

        objectMapper.writeValue(response.getWriter(), Map.of(
                "error", "rate_limit_exceeded",
                "message", "Request quota exhausted. Retry after "
                        + retryAfterSeconds(limiter) + "s.",
                "limit", properties.getCapacity(),
                "refillPerSecond", properties.getRefillPerSecond(),
                "algorithm", limiter.name(),
                "store", provider.storeName(),
                "clientId", clientId));
    }

    /**
     * Seconds until the client may retry, so it backs off for a known interval
     * instead of hammering and deepening the overload.
     *
     * The Redis limiter knows the exact shortfall because the script computes
     * it; the in-memory ones do not, so we fall back to the time for a single
     * token to refill. Either way the value is rounded up and floored at one
     * second — a {@code Retry-After: 0} would invite an immediate retry.
     */
    private long retryAfterSeconds(RateLimiter limiter) {
        long exactMillis = limiter.retryAfterMillis();
        double seconds = exactMillis >= 0
                ? exactMillis / 1000.0
                : 1.0 / properties.getRefillPerSecond();
        return Math.max(1, (long) Math.ceil(seconds));
    }
}
