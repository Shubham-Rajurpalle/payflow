# ADR 003: JWT access tokens, rotating refresh tokens, hashed API keys

**Status:** accepted (Phase 2)

## Context

Two kinds of caller need to authenticate:

- **People** using the dashboard in a browser.
- **Merchant servers** calling the payments API.

Requirements: several application instances behind a load balancer with no shared session store; a session must be revocable (logout, theft, suspended merchant); a database dump must not contain anything usable as a credential; the per-request cost must be small.

The choice is expensive to reverse: token formats end up in merchants' servers and in every dashboard build.

## Decision

1. **Access token:** a JWT signed with HS256 (256-bit key from the environment), valid 15 minutes, carrying only the merchant id. Verified by signature, with no database lookup.
2. **Refresh token:** an opaque random string (256 bits), valid 14 days, stored only as SHA-256. Single use: each refresh rotates it. Tokens from one login share a `family_id`; presenting an already-used token revokes the family.
3. **API keys:** a public id (`pk_live_…`) and a secret (`sk_live_…`, 256 random bits) shown once and stored only as SHA-256, found through a unique index on the hash. Accepted as `Bearer sk_live_…` or HTTP Basic.
4. **Authorization:** API keys get `ROLE_MERCHANT`; dashboard logins also get `ROLE_DASHBOARD`, which is required to manage API keys.

## Alternatives considered

| Option | Why not |
|---|---|
| Server-side sessions (cookie + Redis) | Revocable and simple, but needs a shared store on every request, brings CSRF back, and cross-site cookies are blocked when the dashboard and API are on different sites (free hosting puts them there). |
| One long-lived JWT | Cannot be revoked; a leak is valid until expiry. |
| JWT + a deny-list of revoked `jti`s | Makes JWTs revocable, but needs a lookup per request, which removes the reason for using a JWT. |
| RS256/ES256 (asymmetric) signatures | Right when *other* services verify the tokens (they get only the public key). Here the issuer and the verifier are the same application, so a shared secret is simpler. Switching later only touches `JwtService`. |
| An external identity provider (Keycloak, Auth0) | The real-world answer for many teams, but it hides exactly what this learning project is meant to show, and adds a service to run for free. |
| Refresh tokens without rotation | A stolen token works unnoticed for its whole lifetime. |
| BCrypt for API-key secrets (the reference) | ~100 ms of CPU per API request, and no security gain for a random 256-bit value. |
| JJWT library | Fine, but it is a second JWT stack next to the one Spring Security already ships and version-manages. |

## Consequences

- Any instance can verify an access token with no I/O.
- Logout, key revocation and merchant suspension take effect immediately for refresh tokens and API keys, and within 15 minutes for an access token already issued. That window is accepted.
- API-key authentication costs one indexed query per request. Caching it in Redis is planned with the rate limiter (Phase 8) and must be invalidated on revoke.
- Two tabs refreshing at the same instant with the same refresh token look like reuse and end the session. The dashboard shares one in-flight refresh per tab; across tabs the worst case is a forced re-login.
- There is one signing key and no `kid` header, so changing the key invalidates every access token at once (users are refreshed or logged in again). Accepting two keys during a rotation is a known gap, acceptable at this scale.
- The `refresh_tokens` table grows until expired rows are deleted; the cleanup job arrives with the other scheduled jobs in Phase 11.
