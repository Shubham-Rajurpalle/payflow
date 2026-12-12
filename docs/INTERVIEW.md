# PayForge: interview guide

Everything here is backed by code, a test or a note in this repository; the link after each point says where. If you cannot explain a line of it, open the linked note and read the "Check yourself" questions.

## 1. The pitch

**30 seconds.** "PayForge is a payment gateway like Razorpay, built on Spring Boot 4 and PostgreSQL. A merchant creates a payment with an API key; the gateway scores it for fraud, authorizes it with a bank, captures and refunds it, reconciles the bank's settlement file, and tells the merchant about every change with signed webhooks. The interesting part is correctness under failure: a retried request never charges twice, two captures of the same payment cannot both win, a slow bank cannot take the gateway down, and no event is lost between the database and Kafka."

**2 minutes.** Add: "Money is `long` paise, never `double`. Every payment moves through a state machine with 16 states in which an illegal move is a 409. The bank call is always made **outside** a database transaction: I commit `CAPTURE_PENDING`, call the bank, then commit the result in a second short transaction, so a slow bank never holds a lock or a connection. If the bank times out, the outcome is unknown, so a resolver asks the bank for the real state instead of retrying blindly. Events are written to an outbox table in the same transaction as the change and relayed to Kafka, which gives at-least-once delivery without a distributed transaction; consumers de-duplicate. I load-tested it: below its bank-call limit it answers in about 350 ms at p99 with no errors, and above the limit it refuses work immediately instead of queueing, which I can explain with Little's law. There are 727 automated tests, run against real PostgreSQL, Redis and Kafka through Testcontainers, and CI runs them on every push."

## 2. The twelve decisions

| # | Decision | Alternatives | Why this one | Where |
|---|---|---|---|---|
| 1 | **Modular monolith**: one deployable, one package per feature, modules talk through service classes only | Microservices | One team, one database, transactions across payment + outbox + idempotency are trivial; boundaries are enforced by convention and could be split later | [ADR 001](adr/001-modular-monolith.md) |
| 2 | **UUIDv7 primary keys** | Auto-increment, random UUIDv4 | Not guessable, no central counter, and time-ordered so the index stays compact and cursor pagination works | [ADR 002](adr/002-uuidv7-primary-keys.md) |
| 3 | **Tokens**: 15-minute JWT access token, single-use rotating refresh token with reuse detection, API keys stored as SHA-256 | Server sessions, long-lived JWTs | A stolen refresh token is detected (reuse revokes the family); no secret is stored in a form that can be replayed | [ADR 003](adr/003-authentication-tokens.md) |
| 4 | **Idempotency claim** with `INSERT ... ON CONFLICT DO NOTHING`, a keyed hash of the request, per merchant | Catch the unique-violation exception; a Redis lock | A caught exception aborts the whole Postgres transaction. The hash makes "same key, different body" an error (422) | [ADR 004](adr/004-idempotency-claim.md) |
| 5 | **Pessimistic row lock** (`SELECT ... FOR UPDATE`) with a lock timeout, `@Version` as backstop | Optimistic locking only | Money paths want a loser to wait briefly and get a clear 409, not retry storms; the bank call sits *between* two short locked transactions | [note 05](learning/05-concurrency.md) |
| 6 | **Transactional outbox** + polling relay with `FOR UPDATE SKIP LOCKED` | Publish to Kafka inside the transaction; CDC (Debezium) | No dual-write problem, no extra infrastructure; at-least-once with idempotent consumers | [ADR 005](adr/005-outbox-polling-relay.md) |
| 7 | **Rate limit in Redis** (atomic Lua token bucket); **fail open** for the merchant API, **fail closed** for login | One policy for everything | A Redis outage must not stop payments, but it must not give unlimited password guesses either | [ADR 006](adr/006-rate-limit-redis-failure-policy.md) |
| 8 | **Resilience around the bank**: Bulkhead -> Retry -> CircuitBreaker -> TimeLimiter, order chosen deliberately | Spring `@Retry` annotations | Explicit order, unit-testable; retries only when the request provably never reached the bank | [note 09](learning/09-resilience.md) |
| 9 | **Webhook signatures with a timestamp** (`t=..,v1=HMAC(t + "." + body)`), constant-time compare, SSRF guard | Plain HMAC of the body | A captured request cannot be replayed later; a merchant URL cannot point at the metadata service or the internal network | [note 07](learning/07-webhooks.md) |
| 10 | **Card encrypted (AES-256-GCM) only while a 3-D Secure challenge is open**, wiped the moment it ends | Keep the card until completion; a vault service | The challenge needs the card to resume the payment; keeping it for minutes instead of hours, encrypted, with its own key, limits exposure | [ADR 008](adr/008-card-held-during-3ds.md) |
| 11 | **Settlement: one transaction per bank file**, file identified by SHA-256, `ON CONFLICT DO NOTHING RETURNING` decides who processes it | Process rows as they arrive | A file is applied entirely or not at all, and twice-delivered files are harmless | [ADR 009](adr/009-settlement-one-transaction-per-file.md) |
| 12 | **Audit log written in `REQUIRES_NEW` by an outermost aspect**; **metrics behind a token with only low-cardinality labels**; **live updates by SSE with hint-only messages** | Same-transaction audit; open metrics; WebSocket | The audit row survives a rollback and records the true outcome; metrics cannot leak ids or blow up Prometheus; the stream cannot leak more than the API | [ADR 010](adr/010-audit-log-requires-new-and-disputes-lock-order.md), [011](adr/011-metrics-token-and-low-cardinality.md), [012](adr/012-live-updates-sse.md) |

Also worth knowing: the in-process event transport used by the free demo hosting ([ADR 007](adr/007-in-process-event-transport.md)) and why the demo has no Kafka.

## 3. What happens when things fail

| Failure | What the system does | Proof |
|---|---|---|
| The client retries a request (network blip) | Same `Idempotency-Key` returns the **same** payment with `Idempotent-Replayed: true`; no second charge | `IdempotencyTests`, `scripts/smoke.sh` |
| Same key, different body | 422 | smoke test step 4 |
| Two captures of one payment at the same instant | Exactly one wins, the others get 409; never two winners | `PaymentConcurrencyTests`, the k6 `contended` scenario |
| The bank times out on a capture | Outcome is *unknown*: the payment stays pending and a resolver asks the bank by reference; no blind retry | `PendingResolverTests`, [note 09](learning/09-resilience.md) |
| The bank is down or slow | Circuit opens / bulkhead fills: authorization fails fast as `FAILED acquirer_unavailable`, capture answers 503 "nothing was changed" | [PERFORMANCE.md](PERFORMANCE.md) section 3 |
| The server dies after claiming an idempotency key | A background job resolves keys stuck in PROCESSING from the payment's real state | [ADR 004](adr/004-idempotency-claim.md) |
| The server dies during a 3-D Secure challenge | A safety net fails the payment after a grace period; the encrypted card is wiped | `ThreeDsTests` |
| Kafka is down | Events wait in the outbox table and are published when it returns; payments are unaffected | [note 06](learning/06-outbox-kafka.md) |
| A consumer receives an event twice | `processed_events` de-duplicates | [ADR 005](adr/005-outbox-polling-relay.md) |
| Redis is down | Merchant API keeps working (fail open); login and sign-up answer 503 (fail closed) | [ADR 006](adr/006-rate-limit-redis-failure-policy.md) |
| The merchant's webhook endpoint is down | Retries with growing back-off, each attempt recorded; manual replay from the dashboard | [note 07](learning/07-webhooks.md) |
| A merchant registers a webhook URL pointing inside our network | Refused (private, loopback and link-local addresses; checked again after DNS resolution) | `scripts/smoke.sh` step 7 |
| The bank's settlement file is delivered twice, or has wrong amounts | Second delivery is a no-op; mismatches and missing payments are flagged, never silently fixed | `SettlementTests`, [ADR 009](adr/009-settlement-one-transaction-per-file.md) |
| Writing the audit row fails | Logged as an alert; the customer's result is unchanged | `AuditAspectTests` |
| Traffic exceeds the bank-call capacity | Work above the limit is refused immediately; latency of accepted work stays flat | [PERFORMANCE.md](PERFORMANCE.md) |

## 4. The numbers (laptop, one instance, pretend bank at 300 ms)

Full table, hardware and caveats: [PERFORMANCE.md](PERFORMANCE.md).

- 20 payments/s (create + capture): p50 333 ms, p95 351 ms, p99 373 ms, 0 % refused, 0 unexpected errors.
- First bottleneck: the bank-call bulkhead, 20 concurrent calls / 0.3 s = about 66 bank calls/s, i.e. about 29 payments/s of this mix. Above it the gateway sheds load (24 % of authorizations at 40/s, the model predicts 26 %).
- Second pressure point: the outbox relay falls about 8 s behind at 40/s; events are delayed, not lost.
- 727 tests; CI = backend `verify` + dashboard lint/build + Docker image build on every push.

## 5. Honest limitations and next steps

- **The bank is pretend.** Card numbers decide the outcome (`FakeAcquirer`); no real money can move. A real acquirer integration would need certification, tokenization and PCI scope the project deliberately avoids.
- **One instance was tested.** The design is instance-safe (row locks, `SKIP LOCKED`, per-instance SSE broadcast through Kafka groups), but only one instance was load-tested.
- **Load numbers are from a laptop** that also ran Docker, the database and the load generator.
- **The outbox relay is single-threaded and waits for each acknowledgement.** Easy to pipeline; not needed at demo scale.
- **Free-tier hosting sleeps** when idle and its database is deleted after 30 days; see [deploy.md](deploy.md). The VM-with-Caddy plan in the build plan needs a server.
- **Not done:** multi-currency conversion, partial captures, payouts to merchants' bank accounts, an asymmetric (RS256) token setup for third-party verification.

## 6. Questions to practise

Each learning note ends with 8 to 10 questions and model answers: [learning index](learning/README.md). The highest-value ones, by theme:

- **Money and correctness:** notes [04](learning/04-idempotency.md), [05](learning/05-concurrency.md), [11](learning/11-settlement.md).
- **Distributed systems:** notes [06](learning/06-outbox-kafka.md), [09](learning/09-resilience.md), [14](learning/14-live-dashboard.md).
- **Security:** notes [02](learning/02-auth.md), [07](learning/07-webhooks.md), [10](learning/10-fraud-and-3ds.md), [12](learning/12-audit-and-disputes.md).
- **Operations:** notes [13](learning/13-observability.md), [16](learning/16-load-test.md).
