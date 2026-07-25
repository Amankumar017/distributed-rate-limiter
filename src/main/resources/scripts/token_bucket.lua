-- Token bucket rate limiter, executed atomically inside Redis.
--
-- WHY A SCRIPT AND NOT GET-THEN-SET FROM JAVA
-- Reading the token count, deciding, and writing it back is a read-modify-write.
-- Issued as three separate commands from the application it is exactly the race
-- we removed in Stage 2, except the window is now a network round trip wide, so
-- it is far easier to hit. Redis executes a script as a single atomic unit -- no
-- other command from any client interleaves -- which collapses the whole
-- sequence into one indivisible operation.
--
-- KEYS[1] : bucket key, e.g. "rl:key:abc123"
-- ARGV[1] : capacity (max burst)
-- ARGV[2] : refill rate, tokens per second
-- ARGV[3] : tokens requested by this call
-- ARGV[4] : key TTL in seconds
--
-- Returns { allowed (1|0), tokens_remaining, retry_after_millis }

local capacity     = tonumber(ARGV[1])
local refill_rate  = tonumber(ARGV[2])
local requested    = tonumber(ARGV[3])
local ttl_seconds  = tonumber(ARGV[4])

-- Redis's own clock, not the caller's.
--
-- Gateway instances do not share a clock. If each passed its own timestamp,
-- skew between them would corrupt the shared bucket: a node running fast would
-- credit tokens that had not accrued, and a node running slow would compute a
-- negative elapsed time. Reading TIME here means every node measures against
-- one authoritative clock.
local time = redis.call('TIME')
local now = tonumber(time[1]) + (tonumber(time[2]) / 1000000)

local bucket = redis.call('HMGET', KEYS[1], 'tokens', 'timestamp')
local tokens = tonumber(bucket[1])
local last_refill = tonumber(bucket[2])

-- First request from this client, or the key expired while they were idle.
if tokens == nil or last_refill == nil then
    tokens = capacity
    last_refill = now
end

-- Accrue whatever has dripped in since the last request, capped at capacity so
-- an idle client cannot bank unlimited quota.
local elapsed = math.max(0, now - last_refill)
tokens = math.min(capacity, tokens + (elapsed * refill_rate))

local allowed = 0
local retry_after_millis = 0

if tokens >= requested then
    tokens = tokens - requested
    allowed = 1
else
    -- Time until the shortfall has refilled, so the caller can send a
    -- meaningful Retry-After instead of a guess.
    retry_after_millis = math.ceil(((requested - tokens) / refill_rate) * 1000)
end

redis.call('HSET', KEYS[1], 'tokens', tokens, 'timestamp', now)

-- The TTL is what makes this bounded. An idle client's key simply expires, so
-- Redis reclaims the memory and we never need an eviction sweep of our own.
-- It must be long enough to outlive a full refill, otherwise a client could
-- reset to a full bucket by pausing briefly -- which would defeat the limit.
redis.call('EXPIRE', KEYS[1], ttl_seconds)

return { allowed, math.floor(tokens), retry_after_millis }
