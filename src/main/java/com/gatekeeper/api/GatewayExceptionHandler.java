package com.gatekeeper.api;

import com.gatekeeper.resilience.CircuitBreakerOpenException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

/**
 * Translates upstream failures into responses that tell the client something
 * useful about what went wrong and whether retrying is worthwhile.
 *
 * The distinctions matter. A generic 500 for all three cases would leave the
 * caller unable to tell "the gateway is shielding a broken dependency" from
 * "the dependency answered with an error" from "it never answered at all".
 */
@RestControllerAdvice
public class GatewayExceptionHandler {

    /**
     * The breaker refused to make the call.
     *
     * 503 with Retry-After is the honest answer: the gateway is deliberately
     * unavailable for this route, and it knows exactly when it will try again.
     */
    @ExceptionHandler(CircuitBreakerOpenException.class)
    public ResponseEntity<Map<String, Object>> handleCircuitOpen(CircuitBreakerOpenException e) {
        long retryAfterSeconds = Math.max(1, (long) Math.ceil(e.retryAfterMillis() / 1000.0));

        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds))
                .body(body("circuit_open",
                        "Upstream is unhealthy; the circuit breaker is open and the call was not attempted.",
                        Map.of("breaker", e.breakerName(),
                                "retryAfterMillis", e.retryAfterMillis())));
    }

    /** The upstream answered, with a 5xx. 502 Bad Gateway is the precise status. */
    @ExceptionHandler(HttpServerErrorException.class)
    public ResponseEntity<Map<String, Object>> handleUpstreamError(HttpServerErrorException e) {
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(body("upstream_error",
                        "The upstream service returned an error.",
                        Map.of("upstreamStatus", e.getStatusCode().value())));
    }

    /** No usable response — connection refused, or the read timeout expired. 504. */
    @ExceptionHandler(ResourceAccessException.class)
    public ResponseEntity<Map<String, Object>> handleUpstreamUnreachable(ResourceAccessException e) {
        return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT)
                .body(body("upstream_unreachable",
                        "The upstream service did not respond in time.",
                        Map.of("detail", String.valueOf(e.getMostSpecificCause().getMessage()))));
    }

    private Map<String, Object> body(String error, String message, Map<String, Object> details) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("error", error);
        response.put("message", message);
        response.putAll(details);
        return response;
    }
}
