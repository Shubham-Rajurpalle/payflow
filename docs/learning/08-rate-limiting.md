# Phase 8: rate limiting

## 1. What was built

```
request -> MerchantAuthenticationFilter (who?) -> RateLimitFilter (how fast?) -> authorization -> controller
```

| Path | Bucket key | Size |
|---|---|---|
| `/api/v1/auth/**` (login, signup, refresh, logout) | `rl:ip:auth:<client IP>` | 20 burst, +1 every ~3 s |
| any other `/api/v1/**` with an API key | `rl:key:<apiKeyId>` | by the merchant's plan |
| any other `/api/v1/**` with a dashboard login | `rl:merchant:<merchantId>` | by the plan |
| health, docs, public lists | not limited | |

Plans (`merchants.plan`, migration 012): STARTER 20 burst / 5 per s, PRO 100 / 50 per s, ENTERPRISE 500 / 250 per s (configuration, not code). The plan is cached 30 s so a request does not need a database read.

Responses carry `RateLimit-Limit`, `RateLimit-Remaining`, `RateLimit-Reset` (seconds until the bucket is full again). A refused request gets **429**, `code: rate_limited`, and `Retry-After` (known issue 6: not 422).

### The token bucket
A bucket holds up to `capacity` tokens. Each request takes one. Tokens are added continuously at `refill` per second, never above capacity. So a client may **burst** up to the capacity and then sustain the refill rate. This is friendlier than a fixed window ("100 per minute" lets 200 requests through around a window boundary) and needs only two numbers per key (`tokens`, `last update`).

### The Lua script (`resources/redis/token_bucket.lua`)
Redis executes a script as one indivisible step. The script reads the bucket, adds the refill for the elapsed time, subtracts the cost if enough, writes it back and returns `{allowed, remaining, retryAfterMs, resetMs}`. Doing GET then SET from Java would let two requests read the same count and both pass (a race that would break the limit exactly under load, when it matters). Time comes from `redis.call('TIME')`, so several app servers with different clocks agree. `PEXPIRE` makes Redis forget idle buckets so memory does not grow with every client ever seen.

### Redis failure policy: ADR 006
API: fail **open**; credential endpoints: fail **closed** (503). Redis timeouts: 250 ms.

### Client IP
`request.getRemoteAddr()`. In production `server.forward-headers-strategy: native` makes Tomcat read `X-Forwarded-For`, but only from trusted private-network proxies, so a client cannot invent its address.

## 2. Annotations and classes used for the first time

| Name | What / why |
|---|---|
| `StringRedisTemplate`, `DefaultRedisScript<List>` | Spring's Redis client for string data; runs a Lua script (sent once by SHA, then `EVALSHA`). |
| `OncePerRequestFilter` | Servlet filter base class guaranteeing one run per request even with forwards/error dispatches; `shouldNotFilter` skips paths. |
| `addFilterAfter(filter, MerchantAuthenticationFilter.class)` | Placement in the Spring Security chain; it needs the authenticated principal. |
| `HandlerExceptionResolver` (`handlerExceptionResolver` bean) | Lets a filter hand an exception to `GlobalExceptionHandler`, so 429/503 look like every other error. |
| `@ConfigurationProperties` with `Map<Plan, Limit>` and nested records | Typed, validated limits per plan; enum keys. |
| `ConcurrentHashMap` cache with expiry stamps | Tiny plan cache; avoids a query per request. |
| anonymous subclass of `StringRedisTemplate` in a test | Simulates "Redis is down" without stopping a container. |

## 3. Decisions
- Token bucket over fixed window, sliding-window log and leaky bucket: burst-tolerant, O(1) state, easy to explain (the Lua is 25 lines).
- Limit per **API key**, not per merchant, so one noisy integration cannot starve a merchant's other keys; dashboard sessions share a per-merchant bucket.
- Test profile: STARTER/ENTERPRISE are huge (hundreds of tests act as one merchant); **PRO is tiny on purpose** so the limit tests put their merchant on PRO.
- Every test call comes from a random pretend IP (`TestApi.randomIp`), otherwise hundreds of signups from one address would hit the per-IP limit.

## 4. Tests (17)
Bucket: burst then refusal; refill timing (retry-after hint is right, tokens come back); never above capacity; keys independent; **200 parallel calls, capacity 50 -> exactly 50 allowed**; idle bucket gets an expiry; Redis down -> open/closed policy. HTTP: headers and 429 body + Retry-After; recovery after waiting; per-key and per-merchant isolation; limit follows the plan; dashboard sessions limited; public endpoints and unauthenticated calls untouched; **per-IP login limit shared with signup, other IPs unaffected**.

## 5. Interview questions
1. **Compare token bucket, leaky bucket, fixed window, sliding window.** Fixed: boundary burst of 2x. Sliding log: exact, O(n) memory. Leaky bucket: smooths output, no burst. Token bucket: allows bursts, sustained rate bounded, O(1).
2. **Why a Lua script?** Atomic read-modify-write on shared state; no race between instances; one round trip.
3. **Why Redis time, not the app's?** Several servers have different clocks; the single Redis clock keeps refill consistent.
4. **Why 429 and not 403/422?** The standard "slow down" status; clients and libraries know to back off by `Retry-After`.
5. **Fail open or closed, and why differently per endpoint?** See ADR 006.
6. **How do you rate-limit before login, when you don't know the user?** By IP, with a small bucket; behind proxies read `X-Forwarded-For` only from trusted ones.
7. **What are the weaknesses of IP limiting?** Shared NAT (many users, one IP), botnets (many IPs). Complement with per-account lockout/backoff and CAPTCHA.
8. **Per key or per merchant?** Per key isolates integrations; per merchant caps the account. We do per key plus per-merchant for the dashboard.
9. **How does a plan change reach the limiter?** Within the cache TTL (30 s); trade-off between freshness and a DB read per request.
10. **How do you keep Redis memory bounded?** `PEXPIRE` to the time the bucket would be full again.

## Check yourself
1. A client sends 30 requests in the first second against a 20/5-per-second bucket. How many pass, and when can it send the rest?
2. What breaks if the script used the application server's clock?
3. Why is `/api/v1/payment-states` not limited but `/api/v1/payments` is?
4. During a Redis outage, who can still log in? Who can still create payments?
5. Why does the limit test put its merchant on the PRO plan?
