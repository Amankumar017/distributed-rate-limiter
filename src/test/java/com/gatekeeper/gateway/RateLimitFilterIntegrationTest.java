package com.gatekeeper.gateway;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

/**
 * End-to-end tests through the real filter chain.
 *
 * Limits are overridden here rather than inherited from application.properties
 * so the test does not break when the shipped defaults are retuned.
 */
@SpringBootTest(properties = {
        "gatekeeper.ratelimit.capacity=3",
        "gatekeeper.ratelimit.refill-per-second=1",
        "gatekeeper.ratelimit.algorithm=LOCK_FREE"
})
@AutoConfigureMockMvc
class RateLimitFilterIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    @DisplayName("requests within the limit succeed and report remaining quota")
    void allowsRequestsWithinLimit() throws Exception {
        for (int i = 0; i < 3; i++) {
            mockMvc.perform(get("/api/hello").header("X-API-Key", "within-limit"))
                    .andExpect(status().isOk())
                    .andExpect(header().string("X-RateLimit-Limit", "3"))
                    .andExpect(header().string("X-RateLimit-Algorithm", "token-bucket-lockfree"));
        }
    }

    @Test
    @DisplayName("the request past the limit gets 429 with Retry-After and a JSON body")
    void rejectsBeyondLimit() throws Exception {
        String key = "over-limit";
        for (int i = 0; i < 3; i++) {
            mockMvc.perform(get("/api/hello").header("X-API-Key", key))
                    .andExpect(status().isOk());
        }

        mockMvc.perform(get("/api/hello").header("X-API-Key", key))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("X-RateLimit-Remaining", "0"))
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.error").value("rate_limit_exceeded"))
                .andExpect(jsonPath("$.limit").value(3));
    }

    @Test
    @DisplayName("one client exhausting its quota does not affect another")
    void clientsAreIsolated() throws Exception {
        for (int i = 0; i < 4; i++) {
            mockMvc.perform(get("/api/hello").header("X-API-Key", "noisy-neighbour"));
        }
        mockMvc.perform(get("/api/hello").header("X-API-Key", "noisy-neighbour"))
                .andExpect(status().isTooManyRequests());

        // A shared bucket would have thrown 429 here too. This is the assertion
        // that proves per-client isolation rather than a single global budget.
        mockMvc.perform(get("/api/hello").header("X-API-Key", "quiet-tenant"))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("actuator endpoints stay reachable when a client is throttled")
    void actuatorIsNotRateLimited() throws Exception {
        for (int i = 0; i < 10; i++) {
            mockMvc.perform(get("/api/hello").header("X-API-Key", "health-check-client"));
        }

        // Health must never be throttled: an orchestrator that cannot read it
        // would conclude the instance is dead and restart a healthy pod.
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk());
    }
}
