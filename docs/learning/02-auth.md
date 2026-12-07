# Phase 2: authentication and authorization

**Authentication** = proving who you are. **Authorization** = deciding what you may do. This phase adds both, for two kinds of caller:

| Caller | Proves identity with | Used for |
|---|---|---|
| A person in the dashboard | e-mail + password → **JWT access token** + **refresh token** | Managing the account and API keys |
| A merchant's server | **API key** (`pk_live_…` id + `sk_live_…` secret) | Calling the payments API |

## 1. What was built

```
auth/
  SecurityConfig                  the filter chain: who may call what, CORS, password encoder
  SecurityProperties              typed view of payforge.security.* settings
  MerchantAuthenticationFilter    reads the Authorization header, works out who is calling
  MerchantPrincipal               "who is calling" (merchant id, how they proved it)
  MerchantAuthenticationToken     Spring Security's wrapper around the principal + roles
  ProblemDetailSecurityHandlers   makes 401/403 from the filter chain look like every other error
  JwtService                      issue and verify access tokens (HS256)
  SecretTokens                    random secrets + SHA-256
  AuthService / AuthController    signup, login, refresh, logout
  RefreshToken(+Repository)       refresh tokens, stored hashed
  ApiKeyService / ApiKeyController   create, list, revoke, authenticate
merchant/
  MerchantService                 the merchant module's public API
  MerchantController              GET /merchants/me
payment/
  PaymentService, PaymentController   GET /payments/{id}, scoped by merchant
common/error/
  GlobalExceptionHandler          the one @RestControllerAdvice: every error is ProblemDetail JSON
  NotFoundException, ConflictException, InvalidCredentialsException
```

### Endpoints

| Method and path | Who may call | What it does |
|---|---|---|
| `POST /api/v1/auth/signup` | anyone | Create a merchant, return tokens (201) |
| `POST /api/v1/auth/login` | anyone | Check the password, return tokens |
| `POST /api/v1/auth/refresh` | anyone holding a refresh token | Swap it for a new access + refresh token |
| `POST /api/v1/auth/logout` | anyone holding a refresh token | Revoke that session (204) |
| `GET /api/v1/merchants/me` | JWT or API key | The caller's own merchant |
| `POST /api/v1/api-keys` | JWT only | Create a key; the secret is in this response only |
| `GET /api/v1/api-keys` | JWT only | List keys (no secrets) |
| `DELETE /api/v1/api-keys/{id}` | JWT only | Revoke a key (204) |
| `GET /api/v1/payments/{id}` | JWT or API key | One payment, only if it is the caller's |

### Request flow: `GET /api/v1/payments/{id}` with a token

```
HTTP request
  → CorsFilter                      (browser preflight answered here, before authentication)
  → MerchantAuthenticationFilter
        no Authorization header  → continue as anonymous
        "Bearer sk_live_…"       → ApiKeyService.authenticate (SHA-256 the secret, look it up)
        "Basic pk:sk"            → the same, and the key id must match
        "Bearer <jwt>"           → JwtService.verify (signature, expiry, issuer)
        invalid                  → 401 right here
        valid                    → put MerchantAuthenticationToken in the SecurityContext
  → AuthorizationFilter             (the rules in SecurityConfig: permitAll / hasRole / authenticated)
        anonymous on a private path → 401;  API key on /api-keys → 403
  → PaymentController.get(@AuthenticationPrincipal MerchantPrincipal principal, id)
  → PaymentService.get(principal.merchantId(), id)
  → SELECT … FROM payments WHERE id = ? AND merchant_id = ?
        no row → NotFoundException → GlobalExceptionHandler → 404 ProblemDetail
```

The merchant id **always comes from the verified credential**, never from the URL or the body. A client cannot ask "as merchant X".

### The three tokens, side by side

| | Access token | Refresh token | API-key secret |
|---|---|---|---|
| Looks like | `eyJhbGci…` (JWT) | `rt_` + 43 random chars | `sk_live_` + 43 random chars |
| Lives for | 15 minutes | 14 days, single use | until revoked |
| Checked how | signature (no database) | database lookup by SHA-256 | database lookup by SHA-256 |
| Revocable | no (just expires) | yes | yes |
| Stored on the server | not at all | SHA-256 hash | SHA-256 hash |

Why two tokens for the dashboard? An access token that needs **no database lookup** is fast and lets any instance verify it, but it cannot be revoked. So it is kept short-lived. The refresh token is the opposite: one database lookup every 15 minutes buys the ability to log a session out.

### Refresh-token rotation and reuse detection

Each refresh token works **once**. Using it returns a new pair and revokes the old token. All tokens rotated from one login share a `family_id`.

```
login            → rt1 (family F)
refresh(rt1)     → rt2 (family F), rt1 revoked
refresh(rt2)     → rt3 (family F), rt2 revoked
refresh(rt1)     → rt1 is already revoked: two parties hold it → revoke ALL of family F → 401
refresh(rt3)     → 401 (family is dead); the user must log in again
```

If a refresh token is stolen, either the thief or the real user will present an already-used token sooner or later, and that ends the session for both. Without rotation a stolen token would work silently for 14 days.

The "use it up" step is a single SQL statement:

```sql
UPDATE refresh_tokens SET revoked_at = :now
WHERE token_hash = :hash AND revoked_at IS NULL AND expires_at > :now
```

The database lets exactly one of several simultaneous requests match that `WHERE`. A "SELECT, check in Java, UPDATE" sequence would let two requests both pass the check. `AuthFlowTests.whenTheSameTokenIsUsedTenTimesAtOnceExactlyOneRequestWins` proves it with 10 threads.

### Ownership

Every query takes the merchant id as a parameter: `findByIdAndMerchantId`. A payment that belongs to someone else and a payment that does not exist return the **same 404, byte for byte** (there is a test). A 403 would confirm that the id exists.

### One error shape

Every error is RFC 9457 "problem details" (`Content-Type: application/problem+json`):

```json
{ "type": "urn:payforge:problem:not_found", "title": "Not Found", "status": 404,
  "detail": "Payment not found", "code": "not_found" }
```

`code` is the stable field clients branch on. Validation errors add `errors: [{field, message}]`.

Security errors are raised in servlet **filters**, before Spring MVC, so they would normally bypass `@RestControllerAdvice` and have an empty body. `ProblemDetailSecurityHandlers` hands them to MVC's `HandlerExceptionResolver`, so a 401 from the filter chain has the same shape as a 404 from a service.

## 2. Annotations and classes used for the first time

### Spring Security

| Name | What it does | Why here / alternatives |
|---|---|---|
| `SecurityFilterChain` bean | The ordered list of filters every request passes | One chain for the whole API. Alternative: several chains with `securityMatcher` (useful when parts of an app need different rules, such as an admin UI with sessions). |
| `.csrf(disable)` | Turns off CSRF tokens | CSRF abuses credentials the browser attaches **by itself** (cookies). We use the `Authorization` header, which it does not attach. With cookie auth this line would be a vulnerability. |
| `.cors(withDefaults())` + `CorsConfigurationSource` | Answers the browser's preflight and adds `Access-Control-*` headers | Must sit in the security chain so the unauthenticated `OPTIONS` preflight is answered before the 401 check. The reference used a separate `CorsFilter` bean; that works but its order relative to security is easy to get wrong. |
| `SessionCreationPolicy.STATELESS` | Never create an `HttpSession` | Any instance can serve any request. |
| `authorizeHttpRequests` / `requestMatchers` / `permitAll` / `hasRole` / `authenticated` | The authorization rules, first match wins, ending in "everything else needs login" | Alternative: `@PreAuthorize` on methods. URL rules are in one place and deny by default; method security is easy to forget on a new endpoint. |
| `addFilterBefore(filter, UsernamePasswordAuthenticationFilter.class)` | Places our filter in the chain | That class is only a position marker. |
| `OncePerRequestFilter` | Base class guaranteeing one execution per request (forwards and error dispatches included) | Has `shouldNotFilter` to skip paths. |
| `AbstractAuthenticationToken` | Base class for an `Authentication` | We subclass it so `getPrincipal()` returns our record. Alternative: `UsernamePasswordAuthenticationToken.authenticated(...)`, which works but names the wrong thing. |
| `SecurityContextHolder` | Thread-local holder of "who is the current caller" | Set by our filter; cleared by Spring Security when the request ends. |
| `SimpleGrantedAuthority`, `ROLE_` prefix | A permission as a string. `hasRole("DASHBOARD")` checks for `ROLE_DASHBOARD` | Two roles: `ROLE_MERCHANT` (everyone) and `ROLE_DASHBOARD` (JWT only). |
| `@AuthenticationPrincipal` | Injects `authentication.getPrincipal()` into a controller parameter | Cleaner than reading `SecurityContextHolder` in each method, and easy to test. |
| `AuthenticationEntryPoint` / `AccessDeniedHandler` | Called for 401 / 403 raised inside the filter chain | Ours delegate to the MVC exception resolver. |
| `PasswordEncoder`, `BCryptPasswordEncoder` | Hash and verify passwords | BCrypt is slow on purpose and salts every hash. Alternative: Argon2id (stronger against GPUs, needs Bouncy Castle and memory tuning). BCrypt is the plan's choice and still acceptable. |
| `BadCredentialsException`, `InsufficientAuthenticationException` | Spring's "wrong credentials" / "no credentials" | The handler picks the message from the type. |

### JWT (spring-security-oauth2-jose, Nimbus underneath)

| Name | What it does |
|---|---|
| `NimbusJwtEncoder.withSecretKey(key).algorithm(HS256)` | Signs tokens with HMAC-SHA256. |
| `NimbusJwtDecoder.withSecretKey(key).macAlgorithm(HS256)` | Verifies them. Pinned to HS256: it ignores the `alg` the token claims. |
| `JwtClaimsSet`, `JwsHeader`, `JwtEncoderParameters` | Build the payload (`iss`, `sub`, `iat`, `exp`, `jti`) and header. |
| `JwtTimestampValidator`, `JwtIssuerValidator`, `DelegatingOAuth2TokenValidator` | Checks after the signature: not expired (using our `Clock`), issued by `payforge`. |
| `SecretKeySpec` | Turns the raw key bytes into a `SecretKey`. |

### Configuration

| Name | What it does | Why |
|---|---|---|
| `@ConfigurationProperties(prefix = …)` on a record | Binds `payforge.security.*` to typed fields (`15m` → `Duration`) | One validated object instead of `@Value` strings scattered around. |
| `@Validated` + `@NotBlank`, `@Min`, `@Valid` | Checks the settings at startup | A missing `JWT_SECRET` fails the boot, not the first login. |
| `@ConfigurationPropertiesScan` | Registers every `@ConfigurationProperties` class as a bean | Alternative: `@EnableConfigurationProperties(X.class)` per class. |

### Web / errors

| Name | What it does |
|---|---|
| `@RestControllerAdvice` | A class whose `@ExceptionHandler` methods apply to all controllers. |
| `@ExceptionHandler(X.class)` | "When X is thrown, call this method to build the response." The most specific type wins. |
| `ResponseEntityExceptionHandler` | Spring's base class that already turns MVC errors (bad JSON, 405, 415, type mismatch) into `ProblemDetail`. We extend it to add `code`. |
| `ProblemDetail` | Spring's RFC 9457 body. Extra fields via `setProperty`. |
| `HandlerExceptionResolver` | MVC's "exception → response" machinery; we call it from the security handlers. `@Qualifier("handlerExceptionResolver")` picks the right bean. |
| `@Valid @RequestBody` | Parse JSON into the record, then run its constraints; failure → `MethodArgumentNotValidException` → 400. |
| `@Email`, `@Size`, `@NotBlank` | Jakarta Validation constraints on record components. |
| `@ResponseStatus(CREATED)` | Sets the success status of a controller method. |
| `@PostMapping`, `@DeleteMapping`, `@PathVariable` | Routing and URL parameters. |
| Pattern-matching `switch` (Java 21) | `case NotFoundException e -> 404`: maps exception types to statuses in one readable place. |

### Persistence

| Name | What it does | Why here |
|---|---|---|
| `@Query` (JPQL) | A hand-written query on a repository method | For `join fetch` and for bulk updates. |
| `join fetch` | Loads an association in the same SELECT | API-key auth needs the key **and** its merchant's status: one query instead of two. |
| `@Modifying` | Marks a `@Query` as UPDATE/DELETE; returns the affected row count | The row count is the answer ("did I win the token?"). |
| `clearAutomatically` / `flushAutomatically` | Clear the persistence context after / flush before the bulk update | A bulk UPDATE bypasses entities already loaded in memory; without clearing they show stale data. |
| `@Param` | Names a query parameter | |
| `getReferenceById` | A proxy holding only the id, no SELECT | Setting a foreign key (`new ApiKey(merchant, …)`) does not need the merchant's data. |
| `existsByEmail` | Derived `SELECT … LIMIT 1` | Friendly pre-check; the UNIQUE constraint is the real guard. |
| `saveAndFlush` | INSERT now, not at commit | So the unique violation is thrown inside the `try`. |
| `@Transactional(readOnly = true)` | No dirty checking; hints the driver | For queries. |
| `@Transactional(noRollbackFor = …)` | Commit even though this exception is thrown | `refresh` revokes the family and then throws 401; the revocation must survive. |
| `DataIntegrityViolationException` | Spring's translation of a constraint violation | Caught only to rethrow as `ConflictException`; the transaction still rolls back. |

### Tests

| Name | What it does |
|---|---|
| `@TestComponent` | A bean for tests only; excluded from component scanning, added with `@Import`. |
| `MvcTestResult`, `.exchange()` | Run a MockMvc request and keep the result to assert on several things. |
| `ExecutorService` + `CountDownLatch` | Release N threads at the same instant to provoke a race. |
| `Clock.fixed(…)` | A clock stuck at a chosen instant: produces an expired token without sleeping. |

## 3. Decisions

- **ADR 003** ([docs/adr/003-authentication-tokens.md](../adr/003-authentication-tokens.md)): JWT access token + rotating opaque refresh token + hashed API keys.
- **One authentication filter, not two.** Both credentials arrive in the same header; one class decides by prefix. Fewer ordering questions.
- **The filter is not a `@Component`.** Spring Boot also registers every `Filter` bean with the servlet container, so it would run twice.
- **Bad credentials are rejected even on public endpoints.** A client with a broken token finds out instead of silently being anonymous. The `/auth/**` endpoints are exempt (a stale header must not block login).
- **API keys are found by `SHA-256(secret)`** through a unique index (migration 006). No per-request BCrypt (the reference did that: ~100 ms of CPU on every API call).
- **API keys cannot manage API keys** (`ROLE_DASHBOARD` is JWT-only). A key leaked from a merchant's server cannot mint more keys.
- **`last_used_at` is written at most once a minute**, by a conditional UPDATE.
- **Password hashing happens outside any transaction.** `signup` is not `@Transactional`: hash (slow), then two short transactions.
- **Login runs BCrypt even for an unknown e-mail** (against a dummy hash), and both failures return the identical body, so neither timing nor content reveals which e-mails exist. Signup does reveal it (409 `email_taken`): there is no way around that without e-mail verification.
- **Revoking is a soft delete** (`revoked_at`), so there is a record of which key existed when.
- **Secrets are masked in `toString()`** of every record that carries one (records print all fields by default).
- **Suspended merchants:** API keys and refresh stop at once (both hit the database); an access token keeps working for at most its remaining 15 minutes. That gap is the price of not doing a database lookup per request.
- **`type` is a URN** (`urn:payforge:problem:<code>`), not a URL, until there is a docs page to point at (Phase 15).
- **Dashboard token storage:** access token in memory, refresh token in `localStorage`. The reasoning is at the top of `dashboard/src/session.ts`.

### Left for later phases (deliberately)

- Rate limiting of login and signup (Phase 8).
- A job that deletes expired refresh tokens (Phase 11, with the other scheduled jobs).
- Caching API-key lookups in Redis (Phase 8, with the rate limiter; needs invalidation on revoke).
- E-mail verification and password reset: not in the build plan.

## 4. Tests (331 in total, 46 new)

| Test class | What it proves |
|---|---|
| `JwtServiceTests` (9, unit) | Round trip; the payload is readable (so no secrets in it); expiry to the second; a token signed with another key, a tampered payload and `alg=none` are all rejected; garbage never throws; a short or non-Base64 secret stops startup; the secret is not in `toString()`. |
| `AuthFlowTests` (15) | Signup returns working tokens; password stored as BCrypt; duplicate e-mail (any case) → 409; validation lists every bad field; login; wrong password and unknown e-mail give identical replies; suspended merchant cannot log in; **refresh rotation (old token rejected)**; reuse kills the family; another device's session is unaffected; only the hash is stored; expired and unknown tokens rejected; 10 simultaneous refreshes → exactly one 200; logout revokes and is idempotent. |
| `ApiKeyTests` (9) | Secret shown once and only its hash stored; Bearer, Basic `pk:sk`, Basic `sk:` and lower-case scheme all work; wrong key id / unknown secret / bad Base64 → 401; `last_used_at` throttling; **revoked key rejected**; API key gets 403 on key management; another merchant's key → 404; suspended merchant's key → 401; name required. |
| `SecurityTests` (8) | **401 with no token**, as problem JSON with `WWW-Authenticate`; **invalid, forged and expired tokens → 401**; a broken token is rejected even on a public endpoint; a stale header does not block login; framework errors (404, 405, bad JSON, bad UUID) have the same shape; CORS preflight allowed for the dashboard origin and refused for others. |
| `PaymentOwnershipTests` (5) | Owner reads the payment; **another merchant gets 404**; foreign and missing are byte-identical; the same holds for API keys; no credentials → 401. |

The four acceptance criteria of the build plan are the bold items.

## 5. Interview questions

**1. Why a short-lived access token plus a refresh token, instead of one long-lived JWT?**
A JWT is verified by its signature alone, so it cannot be revoked: it is valid until it expires. A long-lived JWT that leaks is valid for a long time. Keeping it to 15 minutes bounds the damage. The refresh token is checked against the database, so it can be revoked (logout, theft, suspension), and it is used only once every 15 minutes, so the database cost is small.

**2. What is refresh-token rotation and what does reuse detection add?**
Rotation: every refresh returns a new refresh token and invalidates the one used. Reuse detection: if an already-used token shows up again, two parties must hold it, so the whole token family is revoked and the user must log in. A stolen token is therefore usable at most until the legitimate client's next refresh, and the theft is noticed.

**3. How do you make "use this token once" safe under concurrency?**
With one conditional UPDATE (`… WHERE token_hash = ? AND revoked_at IS NULL AND expires_at > now`) and a check of the affected row count. The row lock makes concurrent UPDATEs queue; the second one re-evaluates the WHERE, sees `revoked_at` set and matches zero rows. No application-level lock, no SELECT-then-UPDATE race.

**4. Why is CSRF protection disabled, and when would that be wrong?**
CSRF works because browsers attach cookies automatically to cross-site requests. This API authenticates with the `Authorization` header, which only our own JavaScript adds. If we ever put a token in a cookie, CSRF protection (or `SameSite` cookies plus an anti-CSRF token) would be required again.

**5. Why BCrypt for passwords but SHA-256 for API-key secrets and refresh tokens?**
Passwords are chosen by people and are guessable, so the hash must be slow and salted to make offline guessing expensive. API secrets are 256 random bits: guessing is impossible however fast the hash is, and the hash runs on every API request, so it must be fast. A deterministic hash also lets us look the key up by index.

**6. How does a JWT prove anything, and what are the classic mistakes?**
The signature is an HMAC of header + payload with a server-only key, so any change invalidates it. Mistakes: trusting the token's own `alg` (accepting `none` or switching algorithm), a weak or short key that can be brute-forced offline, not checking `exp`/`iss`, and putting secrets in the payload (it is Base64, readable by anyone).

**7. A merchant requests another merchant's payment id. What happens and why 404 instead of 403?**
The query is `WHERE id = ? AND merchant_id = ?` with the merchant id from the token, so no row is found and the service throws `NotFoundException` → 404. A 403 would confirm that the id exists; identical 404s for "foreign" and "missing" leak nothing.

**8. What is CORS and what does it not protect against?**
A browser rule: a script from origin A may read responses from origin B only if B allows A via `Access-Control-Allow-Origin`. For non-simple requests the browser first sends an `OPTIONS` preflight. It protects users from other websites' scripts. It does not stop curl, Postman or servers, which never apply the rule, so it is not an authentication mechanism.

**9. Why is the authentication filter not a `@Component`?**
Spring Boot registers every `Filter` bean with the servlet container automatically. The same instance would then run once as a plain servlet filter and once inside the Spring Security chain. Creating it with `new` inside `SecurityConfig` keeps it in the security chain only. (The alternative is a `FilterRegistrationBean` with `setEnabled(false)`.)

**10. Where should a browser app keep its tokens?**
There is no perfect place. Memory is safest but lost on reload. `localStorage` survives reloads but is readable by any script (XSS). An `HttpOnly` cookie is invisible to scripts but is sent automatically (CSRF) and is blocked as a third-party cookie when API and UI are on different sites. Here: access token in memory, refresh token in `localStorage`, made safer by rotation and reuse detection. With API and UI on one site I would choose an `HttpOnly`, `SameSite=Strict` cookie for the refresh token.

**11. A 401 raised in a security filter bypasses `@RestControllerAdvice`. Why, and how was it fixed?**
Filters run before the `DispatcherServlet`; controller advice only sees exceptions thrown inside it. The entry point and access-denied handler call MVC's `HandlerExceptionResolver` directly, which finds the advice's `@ExceptionHandler` for that exception type.

## 6. Differences from the reference guides

| Reference | Here | Why |
|---|---|---|
| JJWT 0.12.5 (three artifacts) | `spring-security-oauth2-jose` (Nimbus), version managed by Spring Boot | One dependency, kept in step with Spring Security; decoder pinned to one algorithm. |
| Access token only | Access + rotating refresh token with reuse detection, logout | The build plan requires it. |
| `JwtAuthFilter` and `ApiKeyAuthFilter` as `@Component`s | One filter created with `new` | Avoids the double registration and the ordering question. |
| API-key secret compared with **BCrypt** on every request | Lookup by SHA-256 through a unique index | BCrypt per request costs ~100 ms CPU each and gains nothing for a random 256-bit secret. |
| `BCryptPasswordEncoder(12)` hard-coded | Strength from configuration (10 by default, 4 in tests) | Tests run fast; production can raise it without a code change. |
| Separate `CorsFilter` bean, also for `/ws/**` | `CorsConfigurationSource` used by `http.cors()` | Guaranteed to run inside the security chain before authentication. |
| JWT secret read with `@Value` | `@ConfigurationProperties` record validated at startup, key length checked | Fails fast on a missing or weak key. |
| Errors mapped in several places | One `@RestControllerAdvice`, security errors routed into it | One error shape (RFC 9457) everywhere. |
| Spring Security 6 / Boot 3 APIs | Spring Security 7.2 / Boot 4.2 | `MockMvcTester` (AssertJ) in tests; Jackson 3 (`tools.jackson`) in the test helper. |

## Check yourself

1. A refresh token is used twice, one second apart. Walk through what the server does on each call and what is in the `refresh_tokens` table afterwards.
2. Why would `@Transactional` on `AuthService.signup` be a mistake?
3. An attacker changes `"sub"` in the JWT payload to another merchant's id. At which line of which class does the request fail, and why?
4. Why does an API key get 403 (not 401, not 404) on `GET /api/v1/api-keys`?
5. The dashboard runs on `https://dash.example.com` and the API on `https://api.example.com`. Which setting must change, and what happens in the browser if it does not?
