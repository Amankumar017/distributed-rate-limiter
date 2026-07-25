package com.gatekeeper.api;

import com.gatekeeper.gateway.UpstreamRouter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.Enumeration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Forwards everything under /gateway/** to the configured upstream.
 *
 * Requests reaching here have already passed the rate limit filter, so this
 * layer only deals with routing and upstream failure.
 */
@RestController
public class ProxyController {

    private static final String PREFIX = "/gateway";

    private final UpstreamRouter router;

    public ProxyController(UpstreamRouter router) {
        this.router = router;
    }

    @RequestMapping(PREFIX + "/**")
    public ResponseEntity<byte[]> proxy(HttpServletRequest request,
                                        @RequestBody(required = false) byte[] body) {

        String path = request.getRequestURI().substring(PREFIX.length());
        HttpMethod method = HttpMethod.valueOf(request.getMethod());

        return router.forward(method, path, request.getQueryString(),
                extractHeaders(request), body);
    }

    private HttpHeaders extractHeaders(HttpServletRequest request) {
        HttpHeaders headers = new HttpHeaders();
        Enumeration<String> names = request.getHeaderNames();
        while (names.hasMoreElements()) {
            String name = names.nextElement();
            headers.addAll(name, Collections.list(request.getHeaders(name)));
        }
        return headers;
    }
}
