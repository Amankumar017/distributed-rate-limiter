package com.gatekeeper.gateway;

import com.gatekeeper.config.RateLimitProperties;
import com.gatekeeper.limiter.RateLimiter;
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

    private final RateLimiterRegistry registry;
    private final ClientKeyResolver keyResolver;
    private final RateLimitProperties properties;
    private final ObjectMapper objectMapper;

    /**
     * Constructor injection. Spring supplies each dependency at startup, which
     * keeps the fields final, makes the dependencies obvious from the signature,
     * and lets a test construct the filter directly with stubs. Field injection
     * with {@code @Autowired} gives up all three.
     */
    public RateLimitFilter(RateLimiterRegistry registry,
                           ClientKeyResolver keyResolver,
                           RateLimitProperties properties,
                           ObjectMapper objectMapper) {
        this.registry = registry;
        this.keyResolver = keyResolver;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    /** Health and metrics endpoints must stay reachable when a client is throttled. */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !properties.isEnabled() || request.getRequestURI().startsWith("/actuator");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {

        String clientId = keyResolver.resolve(request);
        RateLimiter limiter = registry.forClient(clientId);

        response.setHeader(HEADER_LIMIT, String.valueOf(properties.getCapacity()));
        response.setHeader(HEADER_ALGORITHM, limiter.name());

        if (limiter.tryConsume()) {
            response.setHeader(HEADER_REMAINING, String.valueOf(limiter.availableTokens()));
            chain.doFilter(request, response);
            return;
        }

        reject(response, limiter, clientId);
    }

    private void reject(HttpServletResponse response, RateLimiter limiter, String clientId)
            throws IOException {

        // Seconds until one token exists again, so the client knows how long to
        // back off instead of hammering and making the overload worse.
        long retryAfterSeconds = (long) Math.ceil(1.0 / properties.getRefillPerSecond());

        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setHeader(HEADER_REMAINING, "0");
        response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds));
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);

        objectMapper.writeValue(response.getWriter(), Map.of(
                "error", "rate_limit_exceeded",
                "message", "Request quota exhausted. Retry after " + retryAfterSeconds + "s.",
                "limit", properties.getCapacity(),
                "refillPerSecond", properties.getRefillPerSecond(),
                "algorithm", limiter.name(),
                "clientId", clientId));
    }
}
