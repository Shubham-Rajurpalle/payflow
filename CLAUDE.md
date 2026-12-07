# PayForge: project rules for Claude Code

## What this project is

PayForge is a payment gateway (like Razorpay or Stripe) that merchants integrate with through a REST API. It is a **learning and portfolio project** for Shubham, a backend engineer (Java/Spring Boot) preparing for interviews. **He must be able to explain every file, annotation and decision.** Optimise for correctness, clarity and teachability, not for feature count.

The full specification is in `docs/BUILD_PLAN.md`. Reference material is in `docs/reference/`: `PayForge_Guide.pdf` (concepts and decisions) and `PayForge_Code_Companion.pdf` (the code from the original build guide). **Use the reference code as the baseline design, but fix every issue listed under "Known issues to fix" below.** Never copy a known bug.

## Stack and versions

- **Java 21** (or 25 if installed; both are LTS) and **Maven** with the wrapper (`./mvnw`).
- **Spring Boot:** the latest **GA 4.x** release (check start.spring.io or spring.io before starting; don't use milestones). Spring Boot 3.5 is out of OSS support. Where Boot 4 differs from the reference guides (Jackson 3 packages, modular starters, `@MockitoBean`, Spring Security 7, Hibernate 7), follow Boot 4 and record the difference in the learning notes.
- **PostgreSQL** (current major), **Redis** (current), **Kafka** in KRaft mode (no ZooKeeper).
- **Liquibase** (YAML changelogs) for migrations. `spring.jpa.hibernate.ddl-auto=validate` always.
- **Testcontainers** for integration tests (real Postgres, Redis, Kafka); JUnit 5, Mockito, AssertJ.
- Dashboard: React + TypeScript + Vite (kept small).
- Verify the current stable versions of every dependency before adding it. Don't rely on memory.

## Code conventions

- **Modular monolith, package by feature:** `merchant`, `auth`, `payment`, `idempotency`, `outbox`, `webhook`, `ratelimit`, `acquirer`, `fraud`, `threeds`, `settlement`, `audit`, `dispute`, `common`. A module talks to another only through its public service API.
- Constructor injection only (`@RequiredArgsConstructor` or explicit constructors). No field injection outside tests.
- DTOs are Java `record`s with Jakarta validation. **Never expose entities in the API.**
- Entities:
  - `@Getter` plus behaviour methods; **no public setters for state**.
  - **No `@Data` on entities.**
  - `@Enumerated(EnumType.STRING)` always; `@ManyToOne(fetch = LAZY)` always.
- Money is `long` paise everywhere (column `BIGINT`). Never `double`.
- IDs are time-ordered UUIDs (UUIDv7: use a library or the Hibernate option that really produces v7, and note in the learning doc which one).
- Errors: one `@RestControllerAdvice` returning `ProblemDetail` (RFC 9457) with a stable `type`/`code`. A custom exception hierarchy:
  - `NotFoundException` → 404
  - `IllegalTransitionException` → **409**
  - `ValidationException` → 400/422
  - `RateLimitedException` → **429 + `Retry-After`**
  - `IdempotencyConflictException` → 409/422

  Don't map generic `IllegalStateException` to business statuses.
- Transactions live on service methods and stay **short**. **Never call the acquirer or any HTTP API inside a DB transaction.**
- Logs: SLF4J with placeholders, structured JSON in prod, and a trace ID in every line. Never log secrets, card data, API keys or full JWTs.
- Comments explain **why**, not what. Add a comment wherever a line encodes a non-obvious decision (locking, idempotency, ordering, security).

## Teaching rules (important)

After each phase in `docs/BUILD_PLAN.md`, write `docs/learning/NN-<phase>.md` containing:

1. What was built and how a request flows through it.
2. **Every annotation and class used for the first time:** what it does, why it's used here, the alternatives and their trade-offs.
3. Decisions made (and an ADR in `docs/adr/NNN-title.md` for anything expensive to reverse: context, decision, alternatives, consequences).
4. The tests written and what each proves.
5. **8–10 interview questions with model answers** about this phase.
6. Anything that differs from the reference guides, and why.

Keep `docs/PROGRESS.md` updated: phase status, what's next, open questions.

## Testing rules

- Every feature gets unit tests and, where it touches the DB/Redis/Kafka, Testcontainers integration tests.
- **Money paths get concurrency tests:** parallel requests via `ExecutorService` + `CountDownLatch`, asserting exactly-once outcomes.
- `./mvnw verify` must pass before every commit. Never skip or disable a failing test to make the build green: fix the cause or explain it and ask.
- Tests never call real external services.

## Git and safety

- Commit at the end of each step with clear messages (`feat(payment): …`, `test(idempotency): …`).
- Never commit secrets. Use `.env` (git-ignored) and `.env.example`.
- **Ask Shubham before:**
  - deploying
  - creating cloud resources or anything that costs money
  - running destructive commands (dropping data, force-pushing)
  - editing a migration that has already been applied (add a new one instead)
- **At the end of each phase, stop** and give:
  1. A short summary.
  2. How to run and try what was built (exact commands).
  3. **5 questions to check Shubham's understanding.**

  Wait for him to say "continue".

## Known issues to fix (they are in the reference code; don't reproduce them)

1. The idempotency claim must not catch a unique-violation **inside** the business transaction (Postgres aborts the whole transaction). Use `INSERT … ON CONFLICT DO NOTHING` and check the affected row count (or a separate `REQUIRES_NEW` transaction in another bean).
2. Idempotency keys are unique **per merchant**: `UNIQUE (merchant_id, idem_key)`. Store a hash of the request body and reject a reused key with a different body.
3. `@Max(10_000_00L)` was ₹10,000, not ₹1,00,000. Use a named constant `MAX_AMOUNT_PAISE = 1_00_000L * 100`.
4. `BaseEntity.version` must be `null` for new entities (not `0L`), or Spring Data treats them as existing and calls `merge()`.
5. The Kafka key is the **payment ID** (not the merchant ID, which creates hot partitions).
6. The rate limiter must be atomic (a Redis Lua script; token bucket or sliding window), per API key and plan, and return **429 + `Retry-After`** (not 422).
7. Webhook signatures must include a **timestamp** (`t=<unix>,v1=<hmac>` over `t + "." + body`), with a tolerance window on verification, constant-time comparison, and SSRF protection on webhook URLs (block private/loopback/link-local IPs, re-check after DNS resolution).
8. **The acquirer call must happen outside any DB transaction:** mark `CAPTURE_PENDING` (or similar) and commit → call the bank → update in a second short transaction. Timeouts mean an **unknown outcome** → status query and reconciliation, never a blind retry.
9. The outbox poller must claim rows with `FOR UPDATE SKIP LOCKED`, so multiple instances don't double-publish, and consumers must be idempotent (a `processed_events` table).
10. Return a stable `PageResponse<T>` DTO (cursor-based), not Spring's `Page`.
11. The Hibernate bind-parameter logging category for Hibernate 6/7 is `org.hibernate.orm.jdbc.bind`.
12. Fraud logging uses the logger, not `System.out`.
13. Container memory: set `-XX:MaxRAMPercentage`; cap thread pools.
