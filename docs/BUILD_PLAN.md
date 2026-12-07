# PayForge: build plan

Each phase ends with: green `./mvnw verify`, commits, `docs/learning/NN-*.md`, an updated `docs/PROGRESS.md`, and a **stop for review** (see CLAUDE.md). Acceptance criteria are the definition of done for each phase.

## Phase 0: project setup

- Generate the Spring Boot 4.x project:
  - Starters: web, validation, data-jpa, security, actuator, data-redis, kafka, liquibase.
  - Dependencies: postgresql driver, lombok, testcontainers, springdoc-openapi (a version compatible with Boot 4).
- `compose.yaml` for local development: Postgres, Redis, Kafka (KRaft). Use the Spring Boot Docker Compose support or plain `docker compose up`.
- Profiles: `dev`, `test`, `prod`. Secrets come only from environment variables. Add `.env.example`.
- GitHub Actions **CI**: on push/PR, run `./mvnw verify` (Testcontainers works on GitHub runners).
- `README.md` skeleton.

**Acceptance:** the app starts against the compose services; `/actuator/health` is UP; CI is green.

## Phase 1: domain model, schema and the state machine

- Liquibase changelogs: `merchants`, `api_keys`, `payments`, `payment_status_history`.
- `BaseEntity` (`@MappedSuperclass`): `id` (UUIDv7), `createdAt`, `updatedAt`, `@Version version` (**null for new**).
- `Payment`:
  - Fields: `amountPaise`, `currency` (ISO 4217, `CHAR(3)`), `status`, `merchant`, `description`, `acquirerRef`, `failureReason`.
  - **No status setter.** Methods: `markProcessing()`, `markAuthorized()`, `markCaptured()`, `markVoided()`, `markRefunded(partial)`, `markFailed()`.
- `PaymentStatus` enum with the transition table (`canTransitionTo`):
  - INITIATED → PROCESSING → AUTHORIZED → CAPTURED → (REFUND_INITIATED → REFUNDED / PARTIALLY_REFUNDED) → SETTLED
  - Branches: VOIDED, FAILED, DISPUTED → DISPUTE_WON / DISPUTE_LOST
- Every transition writes a status-history row.
- DB `CHECK` constraints: `amount_paise > 0`, valid currency length.

**Acceptance:**

- A **parameterised test of every (from, to) pair** against the table.
- Illegal transitions throw `IllegalTransitionException`.
- Repository tests with Testcontainers.

## Phase 2: authentication and authorization

- Merchant signup/login (BCrypt). JWT **access token** (15 min, HS256 with a 256-bit secret from env) + **refresh token** (rotating, stored hashed, revocable). Logout.
- API keys for server-to-server calls:
  - `pk_live_…` public ID + a secret shown **once**, stored as SHA-256.
  - Header: `Authorization: Bearer sk_live_…`, or Basic.
  - Create, list and revoke endpoints.
- `SecurityFilterChain`: stateless, CSRF disabled (with a comment saying why), CORS for the dashboard origin, JWT and API-key filters, `@AuthenticationPrincipal` → `MerchantPrincipal`.
- **Ownership:** every query is scoped by the authenticated merchant; a foreign ID → 404.

**Acceptance:** tests for 401 (no/invalid token), 404 for another merchant's payment, refresh rotation (an old refresh token is rejected), a revoked API key is rejected.

## Phase 3: payments API and the fake acquirer

- Endpoints under `/api/v1/payments`:
  - `POST /` (create + authorize)
  - `GET /{id}`
  - `GET /?status=&cursor=&limit=` (cursor pagination)
  - `POST /{id}/capture`, `POST /{id}/void`, `POST /{id}/refunds` (full or partial; the sum of refunds ≤ the captured amount)
- `AcquirerClient` interface + `FakeAcquirer` (`@Profile({"dev","test"})`) with configurable latency, failure rate, **timeouts** and a decline-by-card-number convention. Exposes `status(acquirerRef)` for unknown-outcome checks.
- **Acquirer calls happen outside DB transactions** (known issue 8): `PROCESSING`/`CAPTURE_PENDING` committed first.
- Validation: `@Positive`, max amount constant, currency pattern. Errors as `ProblemDetail`.

**Acceptance:** happy-path integration tests for every endpoint; refund over-limit rejected; illegal transitions → 409; an acquirer timeout leaves the payment in a pending state (not FAILED, not retried).

## Phase 4: idempotency

- `idempotency_keys(merchant_id, idem_key, request_hash, status PROCESSING|COMPLETED|FAILED, response_status, response_body, created_at, expires_at)` with `UNIQUE (merchant_id, idem_key)`.
- Required `Idempotency-Key` header on every mutating payment endpoint. Claim it with `INSERT … ON CONFLICT DO NOTHING`:
  - 0 rows → load the existing row: COMPLETED + same hash → **replay** the stored status and body; different hash → **422**; PROCESSING → **409** "in progress".
- Store the response on completion.
- A cleanup job deletes keys past `expires_at` (24 h).
- Recovery: keys stuck in PROCESSING beyond N minutes are resolved by checking the payment's real state.

**Acceptance:** a **concurrency test**: 20 threads, the same key and body → exactly one payment, and 19 replays or 409s. A different body with the same key → 422.

## Phase 5: locking and concurrency

- `findByIdForUpdate` (`PESSIMISTIC_WRITE`) for capture/void/refund state changes, plus `@Version` as the backstop.
- A lock-timeout hint, so waiting never hangs.

**Acceptance:** a concurrency test with 10 parallel captures → exactly one succeeds; parallel partial refunds never exceed the captured amount.

## Phase 6: transactional outbox and Kafka

- `outbox_events(id, aggregate_type, aggregate_id, event_type, payload JSONB, status, attempts, created_at, published_at)`, written **in the same transaction** as each state change.
- A poller (`@Scheduled`) claims a batch with `FOR UPDATE SKIP LOCKED`, publishes with **key = paymentId**, `acks=all`, idempotent producer, then marks the rows published. Retry with backoff; a poison event → status FAILED + alert log.
- Consumers (webhook dispatcher, dashboard notifier) are idempotent via `processed_events(consumer, event_id)`.
- Document CDC (Debezium) as the alternative in an ADR.

**Acceptance:** a Testcontainers Kafka test: a state change produces exactly one published event in order per payment; a simulated crash between publish and mark → the duplicate is ignored by the consumer.

## Phase 7: webhooks

- `webhook_endpoints` (url, per-endpoint secret, event types, active), `webhook_deliveries` (status, attempts, next_attempt_at, last_error).
- Signature header `PayForge-Signature: t=<unix>,v1=<hex HMAC-SHA256(secret, t + "." + body)>`. Publish a verification snippet in the docs.
- Retries with exponential backoff + jitter (e.g. 1 m, 5 m, 30 m, 2 h, 6 h), then FAILED; a **manual replay** endpoint.
- **SSRF guard:** only HTTPS in prod; resolve DNS and block private/loopback/link-local/metadata IPs; 5 s timeout; no redirects.

**Acceptance:** WireMock/MockWebServer tests for the signature format, retries and give-up; an SSRF test (`http://169.254.169.254`, `localhost` rejected).

## Phase 8: rate limiting

- A token bucket per API key (capacity/refill by plan: STARTER, PRO, ENTERPRISE) in Redis via **one Lua script**.
- Headers `RateLimit-Limit`, `RateLimit-Remaining`, `Retry-After`. **429** on limit.
- A separate per-IP limit on login.
- A documented decision on fail-open vs fail-closed if Redis is down.

**Acceptance:** a Testcontainers Redis test for burst and refill; concurrent requests never exceed capacity.

## Phase 9: resilience around the acquirer

- Resilience4j: **timeout**, **circuit breaker**, **retry only on safe errors** (connection refused before the request was sent; never on read timeout for capture/refund), **bulkhead**.
- An unknown outcome → `PENDING_CONFIRMATION`; a `@Scheduled` resolver calls `acquirer.status()` and settles the payment.
- Reuse the same upstream reference so a re-sent request is idempotent at the bank.

**Acceptance:** tests with the fake acquirer in failure/timeout modes; the breaker opens and fails fast; no double capture under timeout.

## Phase 10: fraud rules and 3-D Secure (simulated)

- A `fraud_rules` table (amount threshold, velocity per card/merchant per window via Redis counters, BIN blocklist) → a risk score → ALLOW / REVIEW (requires 3DS) / BLOCK.
- 3DS session: `three_ds_sessions` with expiry; a fake issuer page/endpoint completes the challenge; the payment proceeds or fails.

**Acceptance:** a rule matrix test; an expired 3DS session fails the payment.

## Phase 11: settlement and reconciliation

- The fake acquirer generates a daily settlement CSV (some fees, one mismatch, one missing, one extra).
- A nightly job parses the file → `settlement_records` with statuses MATCHED / AMOUNT_MISMATCH / IN_DB_ONLY / IN_FILE_ONLY / PENDING → captured payments become SETTLED. A report endpoint.

**Acceptance:** a test with the generated file produces the expected status counts; re-running the job is idempotent.

## Phase 12: audit log and disputes

- An `@Auditable("ACTION")` annotation + an `@Around` aspect. Writes `audit_logs` (who, action, resource, IP, details) in a **`REQUIRES_NEW`** transaction, so failures are audited too. `@Retention(RUNTIME)`, `@Target(METHOD)`.
- Disputes: open (from a fake acquirer notification) → evidence submission before `respond_by` → WON/LOST; the payment transitions accordingly.

**Acceptance:** tests that the aspect records success and failure; the dispute lifecycle.

## Phase 13: observability

- Actuator (health with liveness/readiness groups; never expose everything).
- Micrometer → Prometheus metrics:
  - `payments_created_total{status}`
  - capture latency histogram
  - outbox lag
  - webhook failures
  - breaker state
- JSON logs with trace/span IDs (Micrometer Tracing).
- An optional `compose.observability.yaml` with Prometheus + Grafana and one dashboard JSON.

**Acceptance:** `/actuator/prometheus` shows the custom metrics; the dashboard loads locally.

## Phase 14: merchant dashboard (small)

- React + TS + Vite:
  - login
  - payments list (cursor pagination, status filter)
  - payment detail with history
  - API keys page (create shows the secret once)
  - webhook endpoints page
  - **live status updates** (STOMP over WebSocket, or SSE; record the choice in an ADR)
- Built as static files and served by Caddy in prod.

**Acceptance:** the main flows work against the local backend; no secrets in the frontend.

## Phase 15: API docs and the demo

- springdoc OpenAPI at `/swagger-ui` (disabled or protected in prod).
- `docs/api.http` (or a Postman collection).
- `scripts/demo.sh`: sign up → API key → create (with an idempotency key) → retry the same request (replay) → capture → refund → show the webhook received (local echo server).

## Phase 16: load test

- A k6 script: create+capture mix, plus concurrent captures on the same payment.
- Record p50/p95/p99, throughput and error rate in `docs/PERFORMANCE.md`, with the hardware used. Find the first bottleneck and write it down.

## Phase 17: deployment (ask before starting)

- **Ask Shubham for:** the server (IP, SSH user), the domain (or use a free DNS name), and GitHub repo access.
  - Recommended server: one Linux VM with ≥4 GB RAM (e.g. Oracle Cloud Always Free ARM or any VPS), **shared with ForgeAI**.
- Multi-stage `Dockerfile`: build with the Maven wrapper → a JRE-only runtime image; a non-root user; layered jar; `-XX:MaxRAMPercentage=75`; a `HEALTHCHECK`.
- `compose.prod.yaml`:
  - Services: app, Postgres (volume), Redis (AOF), Kafka (KRaft, single node), and **Caddy** (automatic HTTPS, reverse proxy, serving the dashboard).
  - Resource limits per service. Only Caddy exposes ports (80/443).
- GitHub Actions **CD**: on push to `main` after CI passes → build a multi-arch image → push to GHCR → SSH to the server → `docker compose pull && up -d` → wait for health → **roll back automatically** to the previous image tag if unhealthy.
- Secrets live in GitHub Actions secrets and a server `.env` (mode 600).
- Backups: a nightly `pg_dump` with 7-day retention (a cron container), plus a **tested restore** command documented in `docs/RUNBOOK.md`.
- Server hardening:
  - SSH keys only.
  - Firewall allowing 22/80/443.
  - Unattended upgrades.

**Acceptance:** the HTTPS URL works; the health check passes; a redeploy from CI works; a rollback works (demonstrate it once); the backup and restore have been tested.

## Phase 18: production verification

- `scripts/smoke.sh <BASE_URL>`: the full demo flow against prod, including an idempotent retry and a webhook delivered to a test receiver. It exits non-zero on any failure.
- A light k6 run against prod (low rate; don't overload a small VM).
- Add a scheduled GitHub Action running the smoke test daily.

**Acceptance:** the smoke test passes against prod; results are recorded in `docs/PROGRESS.md`.

## Phase 19: final documentation

- `README.md`:
  - a one-paragraph pitch
  - a Mermaid architecture diagram
  - run locally in one command
  - the live URL + Swagger
  - the key decisions with links to the ADRs
  - tests and how to run them
- `docs/INTERVIEW.md`:
  - 30 s and 2 min pitches
  - the 12 key decisions with alternatives
  - the failure scenarios and how the system behaves
  - the numbers from the load test
  - known limitations and next steps
- `docs/learning/` index.
