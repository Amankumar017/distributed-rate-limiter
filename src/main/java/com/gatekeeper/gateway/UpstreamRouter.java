package com.gatekeeper.gateway;

import com.gatekeeper.config.GatewayProperties;
import com.gatekeeper.resilience.CircuitBreaker;
import com.gatekeeper.resilience.RetryPolicy;
import java.net.URI;
import java.util.Set;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Forwards a request to the upstream, guarded by a retry and a circuit breaker.
 */
@Component
public class UpstreamRouter {

    /**
     * Methods safe to replay.
     *
     * Retrying is only correct when repeating the call has the same effect as
     * making it once. GET, HEAD, PUT and DELETE are idempotent by the HTTP spec;
     * POST and PATCH are not, so a retry after a timeout could create a second
     * order or charge a card twice — and a timeout cannot distinguish "the
     * request never arrived" from "it succeeded but the response was lost".
     * Making POST retryable requires an idempotency key the upstream honours,
     * which is a contract this gateway cannot assume.
     */
    private static final Set<HttpMethod> IDEMPOTENT_METHODS =
            Set.of(HttpMethod.GET, HttpMethod.HEAD, HttpMethod.PUT,
                    HttpMethod.DELETE, HttpMethod.OPTIONS);

    /**
     * Hop-by-hop headers, which describe a single connection rather than the
     * message, and must not be forwarded to the next hop.
     */
    private static final Set<String> HOP_BY_HOP_HEADERS = Set.of(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailer", "transfer-encoding", "upgrade", "host", "content-length");

    private final RestClient restClient;
    private final CircuitBreaker circuitBreaker;
    private final RetryPolicy retryPolicy;
    private final GatewayProperties properties;

    public UpstreamRouter(RestClient restClient,
                          CircuitBreaker circuitBreaker,
                          RetryPolicy retryPolicy,
                          GatewayProperties properties) {
        this.restClient = restClient;
        this.circuitBreaker = circuitBreaker;
        this.retryPolicy = retryPolicy;
        this.properties = properties;
    }

    /**
     * Sends the request upstream and returns its response.
     *
     * Retry sits outside the breaker deliberately, so every attempt is recorded
     * and the breaker can trip part-way through a retry sequence — at which
     * point the remaining attempts are rejected instantly rather than sent to a
     * dependency already known to be down.
     */
    public ResponseEntity<byte[]> forward(HttpMethod method,
                                          String path,
                                          String queryString,
                                          HttpHeaders headers,
                                          byte[] body) {

        URI target = buildTargetUri(path, queryString);
        String description = method + " " + target;

        if (IDEMPOTENT_METHODS.contains(method)) {
            return retryPolicy.execute(
                    () -> circuitBreaker.execute(() -> call(method, target, headers, body)),
                    description);
        }
        return circuitBreaker.execute(() -> call(method, target, headers, body));
    }

    private ResponseEntity<byte[]> call(HttpMethod method, URI target,
                                        HttpHeaders headers, byte[] body) {
        RestClient.RequestBodySpec spec = restClient.method(method)
                .uri(target)
                .headers(target_ -> copyForwardableHeaders(headers, target_));

        if (body != null && body.length > 0) {
            spec.body(body);
        }

        return spec.retrieve()
                // A 4xx is the caller's mistake, not the upstream failing. Letting
                // it count towards the failure rate would let a client trip the
                // breaker for everyone just by sending bad requests. It is passed
                // through untouched; only 5xx and transport errors propagate as
                // exceptions and are recorded as failures.
                .onStatus(HttpStatusCode::is4xxClientError, (request, response) -> { })
                .toEntity(byte[].class);
    }

    private void copyForwardableHeaders(HttpHeaders source, HttpHeaders target) {
        source.forEach((name, values) -> {
            if (!HOP_BY_HOP_HEADERS.contains(name.toLowerCase())) {
                target.addAll(name, values);
            }
        });
    }

    private URI buildTargetUri(String path, String queryString) {
        StringBuilder url = new StringBuilder(properties.getUpstreamBaseUrl());
        if (!path.isEmpty() && !path.startsWith("/")) {
            url.append('/');
        }
        url.append(path);
        if (queryString != null && !queryString.isEmpty()) {
            url.append('?').append(queryString);
        }
        return URI.create(url.toString());
    }

    public CircuitBreaker circuitBreaker() {
        return circuitBreaker;
    }
}
