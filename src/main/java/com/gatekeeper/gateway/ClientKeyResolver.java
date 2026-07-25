package com.gatekeeper.gateway;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Decides which identity a request should be rate limited against.
 *
 * Order matters. An API key identifies a paying account and is the correct unit
 * to bill and limit, so it wins. IP is the fallback for anonymous traffic, and
 * it is a deliberately weak one: clients behind corporate NAT or a mobile
 * carrier share an address, so limiting by IP punishes them collectively.
 */
@Component
public class ClientKeyResolver {

    static final String API_KEY_HEADER = "X-API-Key";
    private static final String FORWARDED_FOR_HEADER = "X-Forwarded-For";

    public String resolve(HttpServletRequest request) {
        String apiKey = request.getHeader(API_KEY_HEADER);
        if (StringUtils.hasText(apiKey)) {
            return "key:" + apiKey;
        }
        return "ip:" + clientIp(request);
    }

    /**
     * Behind a load balancer {@code getRemoteAddr()} returns the balancer, so
     * every client would share one bucket. X-Forwarded-For carries the original
     * address as the first entry of a comma-separated chain.
     *
     * SECURITY NOTE: this header is client-supplied and trivially spoofed, so
     * trusting it means an attacker can mint unlimited identities and bypass
     * the limit entirely. It is only safe when a trusted proxy is known to
     * overwrite it. Production would gate this behind a
     * {@code trust-proxy-headers} flag, defaulting to off.
     */
    private String clientIp(HttpServletRequest request) {
        String forwardedFor = request.getHeader(FORWARDED_FOR_HEADER);
        if (StringUtils.hasText(forwardedFor)) {
            int comma = forwardedFor.indexOf(',');
            String first = comma >= 0 ? forwardedFor.substring(0, comma) : forwardedFor;
            String trimmed = first.trim();
            if (!trimmed.isEmpty()) {
                return trimmed;
            }
        }
        return request.getRemoteAddr();
    }
}
