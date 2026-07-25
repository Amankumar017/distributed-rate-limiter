# Gatekeeper

A distributed rate limiter and API gateway built in Java 21 and Spring Boot 4.

Rate limiting algorithms are implemented from scratch rather than pulled from a library, so the
concurrency, atomicity and failure-mode decisions are explicit and testable.

## Why this exists

Every public API needs to bound how much traffic a single client can consume. Doing that correctly
is harder than it looks: the counter update is a read-modify-write, which races under concurrency,
and the state has to be shared once the service runs on more than one instance.

This project works through both problems and measures the result.

## Features

- **Token bucket rate limiting** with lazy, arithmetic refill — no background timer threads
- **Four implementations** behind one interface: unsynchronised (a benchmark baseline), lock-based,
  lock-free via compare-and-swap, and Redis-backed
- **Distributed enforcement** — an atomic Lua script keeps one shared budget per client across every
  instance, so replicas do not each grant a full quota
- **Bounded memory** — Redis keys carry a TTL, so idle clients expire without an eviction sweep
- **Configurable failure mode** — fail open or fail closed when Redis is unreachable
- **Circuit breaker** — a hand-rolled CLOSED/OPEN/HALF_OPEN state machine that stops calling an
  upstream known to be failing, with a bounded probe phase to test recovery
- **Retry with full jitter** — exponential backoff randomised across the whole interval, applied
  only to idempotent methods
- **Per-client isolation** — each API key gets an independent budget, so one noisy client cannot
  consume another's quota
- **Standards-compliant HTTP** — `429 Too Many Requests` with `Retry-After` and `X-RateLimit-*`
  headers
- **Configurable at runtime** — store, algorithm, capacity and refill rate bind from configuration
  and are validated at startup
- **Health endpoints exempt** from limiting, so a traffic spike cannot fail a liveness probe
- **Prometheus metrics and a provisioned Grafana dashboard**, covering throttling decisions,
  circuit breaker state and latency percentiles
- **Runs as a container stack** — two gateway instances, Redis, Prometheus and Grafana via one
  `docker compose up`

## Architecture

```
Request
   |
   v
RateLimitFilter  (servlet filter, highest precedence)
   |
   +-- ClientKeyResolver ---> API key, else client IP
   |
   +-- RateLimiterProvider -+-> in-memory: ConcurrentHashMap<clientId, RateLimiter>
   |                        |
   |                        +-> redis: atomic Lua script, state shared across instances
   |
   +-- allowed? --- no ---> 429 + Retry-After   (controller never runs)
   |
  yes
   |
   v
DispatcherServlet -> ProxyController
   |
   v
UpstreamRouter
   |
   +-- RetryPolicy      idempotent methods only, exponential backoff with full jitter
   |      |
   |      +-- CircuitBreaker    CLOSED -> OPEN -> HALF_OPEN
   |             |
   |             +-- open? --> 503 + Retry-After, upstream never contacted
   |
   v
Upstream service
```

Rate limiting runs as a **servlet filter** rather than an interceptor or an AOP aspect. A filter
executes before Spring MVC dispatch, so a rejected request costs no handler resolution, no argument
binding and no database call — which is the entire point of shedding load early.

## Results

### Throughput

200 concurrent clients across 50 API keys, 20 seconds, JVM warmed, 12-core machine:

| Store | Throughput | p50 | p95 | p99 | p99.9 | Errors |
|---|---|---|---|---|---|---|
| In-memory | **18,707 req/s** | 9.8 ms | 20.3 ms | 29.4 ms | 46.8 ms | 0 |
| Redis | **3,548 req/s** | 56.1 ms | 87.2 ms | 111.1 ms | 149.3 ms | 0 |

The gap is the cost of correctness across instances: one Redis round trip per request.

Two caveats worth stating. Redis ran in Docker Desktop on Windows, which routes through WSL2 with
port forwarding, so the distributed figure is pessimistic relative to Redis on the same Linux host.
And the generator is closed-loop — each worker waits for a response before sending again — so it
under-reports latency under saturation compared to an open-loop tool such as k6 or wrk2.

Reproduce with:

```bash
./mvnw -q compile
java -cp target/classes com.gatekeeper.loadtest.LoadTest http://localhost:8080/api/hello 200 20 50
```

### Correctness under concurrency

10 threads issuing 200 requests each against a bucket of capacity 1,000:

| Implementation | Admitted (expected 1,000) | Verdict |
|---|---|---|
| `TokenBucket` (unsynchronised) | up to **2,000** | leaks 100% of its quota |
| `SynchronizedTokenBucket` | 1,000 every run | correct |
| `LockFreeTokenBucket` | 1,000 every run | correct |

The unsynchronised version is retained deliberately as a baseline: `availableTokens -= 1` is a
read-modify-write, so two threads can both observe the last token and both be admitted.

### Throughput

Capacity above the offered load, so every request takes the full read-modify-write path
(12-core machine, JVM warmed):

| Implementation | Throughput |
|---|---|
| `SynchronizedTokenBucket` | 19.3M ops/s |
| `LockFreeTokenBucket` | 5.2M ops/s |

The lock-free version is slower **in this benchmark** because all 10 threads contend on a single
bucket: most CAS attempts fail and retry, and each success allocates a new state object. Real
traffic spreads across many API keys, so per-bucket contention is close to zero and the lock-free
implementation is the better default — which is why it ships as the default.

## Design decisions

**Lazy refill instead of a background timer.** A scheduled task per bucket would mean one thread per
API key, which does not scale. Tokens are instead computed on read as `elapsed x rate`, capped at
capacity — mathematically identical, O(1) per request, zero background threads.

**`System.nanoTime()` rather than `currentTimeMillis()`.** Wall-clock time can jump backwards when
NTP corrects the system clock, which would make the elapsed-time calculation negative and corrupt
the bucket. `nanoTime()` is monotonic.

**Fractional token accounting.** Token counts are stored as `double`. With integer arithmetic a
refill of less than one token truncates to zero, so a slow-refilling bucket would never refill.

**`computeIfAbsent` for bucket creation.** `containsKey` followed by `put` is a check-then-act race:
two threads can both create a bucket and one silently replaces the other, granting that client a
fresh full budget.

**Retry sits outside the circuit breaker.** Every attempt is then recorded, so the breaker can trip
part-way through a retry sequence and reject the remaining attempts instantly. With the breaker on
the outside, one request could hammer a dead upstream three times before the breaker saw a failure.

**Retries are restricted to idempotent methods.** A timeout cannot distinguish "the request never
arrived" from "it succeeded but the response was lost", so replaying a POST could duplicate an
order. Making POST retryable requires an idempotency key the upstream honours.

**4xx responses do not count as upstream failures.** They are the caller's mistake. Counting them
would let one client trip the breaker for every other client.

**The breaker window is bits in a `long`.** One bit per recent call means the failure count is a
single `Long.bitCount`, and the entire breaker state fits in one immutable record that can be
swapped by compare-and-swap. The trade-off is a hard ceiling of 64 calls per window.

### Distributed enforcement

Capacity 5, requests alternating between two instances sharing one Redis:

```
req 1  -> instance A (:8080)  200   remaining 4
req 2  -> instance B (:8081)  200   remaining 3
req 3  -> instance A (:8080)  200   remaining 2
req 4  -> instance B (:8081)  200   remaining 1
req 5  -> instance A (:8080)  200   remaining 0
req 6  -> instance B (:8081)  429
req 7  -> instance A (:8080)  429
```

Exactly five admissions across two JVMs. With per-instance state the same ten requests would have
produced ten successes.

### Circuit breaker

Upstream switched to failing, requests sent through the gateway. `callsReceived` is the number of
requests that actually reached the upstream:

```
req 1: HTTP 502   circuit OPEN, failureRate 0.5   upstream callsReceived: 3
req 2: HTTP 503   circuit OPEN                    upstream callsReceived: 3
req 3: HTTP 503   circuit OPEN                    upstream callsReceived: 3
req 4: HTTP 503   circuit OPEN                    upstream callsReceived: 3
```

The upstream was contacted three times — the retry attempts of the first request — and never again.
After repair and the cool-off, three successful probes closed the breaker and reset the window.

Client errors do not trip it: ten upstream 400s left the failure rate at 0.0 and the breaker CLOSED.

## Known limitations

- **`X-Forwarded-For` is trusted when present.** The header is client-supplied and spoofable, so an
  attacker could mint unlimited identities. It is only safe behind a proxy known to overwrite it,
  and should be gated behind a configuration flag defaulting to off.
- **Redis tests skip when Redis is absent** rather than provisioning one. Testcontainers would make
  the suite self-contained.
- **In-memory mode does not evict.** It remains the default for local development, where a Redis
  dependency would be friction for no benefit; the Redis store is required for any real deployment.

## Getting started

Requires JDK 21. Maven is not needed — the wrapper downloads it.

### Full stack in containers

Two gateway instances behind one Redis, with Prometheus and Grafana:

```bash
docker compose up -d --build
```

| Service | URL |
|---|---|
| Gateway A | http://localhost:8080 |
| Gateway B | http://localhost:8081 |
| Grafana dashboard | http://localhost:3000 |
| Prometheus | http://localhost:9090 |

Grafana opens straight onto the "Gatekeeper" dashboard — no login, since the stack is local-only.

### Running from source

```bash
docker compose up -d redis # Redis on :6379
./mvnw test                # 54 tests
./mvnw spring-boot:run     # starts on :8080, in-memory store
```

For distributed mode, activate the `redis` profile:

```bash
./mvnw spring-boot:run -Dspring-boot.run.profiles=redis
```

To see enforcement hold across instances, start a second one on another port and alternate requests
between them:

```bash
./mvnw spring-boot:run -Dspring-boot.run.profiles=redis \
  -Dspring-boot.run.arguments=--server.port=8081
```

```bash
# Consume the quota (default capacity 5, refill 2/sec)
for i in $(seq 1 8); do
  curl -s -o /dev/null -w "%{http_code}\n" -H "X-API-Key: demo" http://localhost:8080/api/hello
done
# 200 200 200 200 200 429 429 429
```

Run the benchmarks directly:

```bash
./mvnw -q compile
java -cp target/classes com.gatekeeper.limiter.RaceConditionDemo
```

## Configuration

| Property | Default | Description |
|---|---|---|
| `gatekeeper.ratelimit.enabled` | `true` | Master switch |
| `gatekeeper.ratelimit.capacity` | `5` | Maximum burst |
| `gatekeeper.ratelimit.refill-per-second` | `2` | Sustained rate |
| `gatekeeper.ratelimit.algorithm` | `LOCK_FREE` | `LOCK_FREE` or `LOCKED` (in-memory store only) |
| `gatekeeper.ratelimit.store` | `MEMORY` | `MEMORY` or `REDIS` |
| `gatekeeper.ratelimit.key-ttl-seconds` | `3600` | Redis key TTL; must exceed a full refill period |
| `gatekeeper.ratelimit.fail-open` | `true` | Admit (`true`) or reject (`false`) when Redis is down |
| `gatekeeper.ratelimit.max-tracked-clients` | `100000` | Warn threshold for in-memory registry size |
| `gatekeeper.gateway.upstream-base-url` | `http://localhost:8080/upstream` | Where `/gateway/**` is forwarded |
| `gatekeeper.gateway.read-timeout-millis` | `2000` | Upstream read timeout |
| `gatekeeper.gateway.window-size` | `20` | Calls the failure rate is computed over (max 64) |
| `gatekeeper.gateway.minimum-calls` | `5` | Calls required before the breaker may trip |
| `gatekeeper.gateway.failure-rate-threshold` | `0.5` | Rate at which the breaker opens |
| `gatekeeper.gateway.open-duration-millis` | `5000` | Cool-off before probes are admitted |
| `gatekeeper.gateway.half-open-probes` | `3` | Successful probes required to close |
| `gatekeeper.gateway.max-attempts` | `3` | Total attempts including the first; `1` disables retry |

## Testing

```
TokenBucketTest                  17 tests   algorithm contract, run against all implementations
ThreadSafetyTest                  3 tests   no over-admission under 10-thread load
RateLimitFilterIntegrationTest    4 tests   full filter chain via MockMvc
RedisRateLimitIntegrationTest     5 tests   Lua script, TTL and shared state against a real Redis
CircuitBreakerTest               13 tests   every state transition, plus probe limits under 20 threads
RetryAndBackoffTest              11 tests   backoff bounds, jitter spread, retry ordering rules
GatekeeperApplicationTests        1 test    context loads
```

The algorithm suite is parameterized over every implementation, so a new algorithm inherits the
whole contract test and any behavioural drift fails immediately. The Redis suite skips rather than
fails when Redis is unreachable, so a fresh checkout still builds green.

## Roadmap

- [x] Redis-backed counters with atomic Lua scripts, for state shared across instances
- [ ] Testcontainers, so the Redis suite provisions its own instance
- [x] Circuit breaker and upstream request routing with retry and jittered backoff
- [ ] Sliding window log and sliding window counter algorithms
- [ ] Bulkhead limiting concurrent in-flight calls per upstream
- [ ] Per-route breakers rather than one global breaker
- [x] Prometheus metrics and a provisioned Grafana dashboard
- [x] Container stack and a virtual-thread load generator
- [ ] Open-loop load generation (k6 or wrk2) to remove coordinated omission
- [ ] Prometheus alerting rules — metrics nobody looks at are not monitoring

## Tech stack

Java 21 (LTS) · Spring Boot 4.0.7 · Maven · JUnit 5 · Docker
