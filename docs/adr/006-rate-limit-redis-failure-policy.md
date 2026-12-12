# ADR 006: when Redis is down, the merchant API fails open and the credential endpoints fail closed

**Status:** accepted

## Context
Rate limits live in Redis (a shared, atomic token bucket). If Redis is unreachable we cannot count. The two choices are *fail open* (let requests through, unlimited) and *fail closed* (refuse them).

## Decision
- **Merchant API (`/api/v1/**` except auth): fail open.** A gateway that stops taking payments because its counter store is down turns a cache-sized outage into a revenue outage. For the minutes Redis is down, payments are still protected by authentication, idempotency and row locks; only the *speed cap* is missing. A warning is logged on every failed check (`degraded` decisions carry no RateLimit headers).
- **Credential endpoints (login, signup, refresh): fail closed (503, `rate_limiter_unavailable`).** The limit there is the only brute-force protection besides BCrypt's cost; an attacker who can knock Redis over (or simply wait for an outage) must not get unlimited guesses. Merchants already logged in keep working (access tokens need no login).
- Both are configuration (`payforge.ratelimit.api-on-redis-error`, `auth-on-redis-error`). Redis timeouts are 250 ms so a dead Redis costs a request a quarter of a second, not a minute.

## Alternatives
- Fail open everywhere: simplest, but opens brute force during any Redis incident.
- Fail closed everywhere: safest against abuse, but the money path depends on a cache.
- Local in-memory fallback limiter during an outage: a good refinement (per-instance limits keep roughly-correct protection); not done yet, noted in the learning file.

## Consequences
- During a Redis outage a misbehaving merchant can exceed their plan; monitoring should alert on the warning log (Phase 13).
- During a Redis outage nobody can log in or sign up (acceptable: rare, short, and not a payment path).
