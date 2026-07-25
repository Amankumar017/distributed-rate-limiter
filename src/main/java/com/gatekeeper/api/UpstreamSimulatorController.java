package com.gatekeeper.api;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Stands in for an external service the gateway depends on.
 *
 * Its health is switchable at runtime so circuit breaker behaviour can be
 * demonstrated deterministically — a randomly flaky endpoint would make the
 * transitions hard to observe and impossible to assert on.
 *
 * This is demo scaffolding, not part of the gateway. In a real deployment the
 * upstream is a separate service and this class would not exist.
 */
@RestController
@RequestMapping("/upstream")
public class UpstreamSimulatorController {

    private final AtomicBoolean healthy = new AtomicBoolean(true);
    private final AtomicLong latencyMillis = new AtomicLong(0);
    private final AtomicInteger callsReceived = new AtomicInteger();

    @GetMapping("/resource")
    public ResponseEntity<Map<String, Object>> resource() throws InterruptedException {
        int call = callsReceived.incrementAndGet();

        long latency = latencyMillis.get();
        if (latency > 0) {
            Thread.sleep(latency);
        }

        if (!healthy.get()) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("status", "upstream failure (simulated)", "call", call));
        }
        return ResponseEntity.ok(Map.of("status", "upstream ok", "call", call));
    }

    /** Rejected by the upstream itself; used to prove 4xx does not trip the breaker. */
    @GetMapping("/bad-request")
    public ResponseEntity<Map<String, Object>> badRequest() {
        callsReceived.incrementAndGet();
        return ResponseEntity.badRequest()
                .body(Map.of("status", "client error (simulated)"));
    }

    @PostMapping("/control")
    public Map<String, Object> control(@RequestParam(required = false) Boolean healthy,
                                       @RequestParam(required = false) Long latencyMillis,
                                       @RequestParam(required = false) Boolean resetCounter) {
        if (healthy != null) {
            this.healthy.set(healthy);
        }
        if (latencyMillis != null) {
            this.latencyMillis.set(latencyMillis);
        }
        if (Boolean.TRUE.equals(resetCounter)) {
            this.callsReceived.set(0);
        }
        return state();
    }

    @GetMapping("/state")
    public Map<String, Object> state() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("healthy", healthy.get());
        body.put("latencyMillis", latencyMillis.get());
        body.put("callsReceived", callsReceived.get());
        return body;
    }
}
