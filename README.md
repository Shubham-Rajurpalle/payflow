# PayForge

A payment gateway (think Razorpay or Stripe) that merchants call through a REST API: create a payment, authorize and capture it with a (pretend) bank, refund it, reconcile the bank's settlement file, and get signed webhooks for every change. It is built to show **correctness under failure**: a retried request never charges twice, two captures of one payment cannot both win, a slow bank cannot take the gateway down, and no event is lost between the database and Kafka.

It is a learning and portfolio project; the bank is a simulator, so no real money can ever move. Every decision is written down in `docs/`.

**Status:** Phases 0 to 16 are built, tested (727 automated tests) and documented. Phase 17 (hosting) is prepared in [docs/deploy.md](docs/deploy.md) and waits for the owner's free-tier sign-ins; the smoke test and daily check (Phase 18) and the interview guide (Phase 19) are written and ready for the live URL. Details: [docs/PROGRESS.md](docs/PROGRESS.md).

**Live demo:** not deployed yet. After the hosting sign-in steps in [docs/deploy.md](docs/deploy.md) the URL goes here (the Swagger reference is at `/swagger-ui` locally and is switched off in production).

## How it fits together

```mermaid
flowchart LR
    M["Merchant server"] -->|"REST + API key"| API
    D["Dashboard (React)"] -->|"REST + login token"| API
    D -.->|"live updates (SSE)"| API

    subgraph APP["PayForge: one Spring Boot application"]
        API["Controllers + security filters: auth, rate limit, idempotency"]
        SVC["Services: payment state machine, fraud, 3-D Secure, settlement, disputes, audit"]
        RELAY["Outbox relay"]
        HOOKS["Webhook dispatcher"]
        API --> SVC
    end

    SVC -->|"short transactions, row locks"| PG[("PostgreSQL")]
    API -->|"token bucket (Lua)"| RD[("Redis")]
    SVC ==>|"never inside a transaction: bulkhead, retry, circuit breaker, timeout"| BANK["Acquirer (pretend bank)"]
    PG -->|"outbox table"| RELAY
    RELAY -->|"at-least-once, keyed by payment id"| KF[("Kafka")]
    KF --> HOOKS
    KF --> API
    HOOKS -->|"signed POST, retries, SSRF guard"| MS["Merchant webhook endpoint"]
```

A payment's life: `INITIATED -> (REQUIRES_ACTION) -> PROCESSING -> AUTHORIZED -> CAPTURE_PENDING -> CAPTURED -> (REFUND_INITIATED / PARTIALLY_REFUNDED / REFUNDED) -> SETTLED`, with `FAILED`, `VOIDED` and the dispute states on the side. 16 states, every legal move in one table, every illegal move a 409 (try it on the dashboard's "Payment states" page).

## Key decisions

| Decision | Read |
|---|---|
| One modular monolith, package per feature | [ADR 001](docs/adr/001-modular-monolith.md) |
| UUIDv7 primary keys | [ADR 002](docs/adr/002-uuidv7-primary-keys.md) |
| Short JWT + rotating refresh token + hashed API keys | [ADR 003](docs/adr/003-authentication-tokens.md) |
| Idempotency claimed with `INSERT ... ON CONFLICT DO NOTHING` | [ADR 004](docs/adr/004-idempotency-claim.md) |
| Transactional outbox with a `SKIP LOCKED` relay | [ADR 005](docs/adr/005-outbox-polling-relay.md) |
| Rate limiter: fail open for payments, fail closed for login | [ADR 006](docs/adr/006-rate-limit-redis-failure-policy.md) |
| In-process event transport for the free demo | [ADR 007](docs/adr/007-in-process-event-transport.md) |
| Card kept encrypted only while a 3-D Secure challenge is open | [ADR 008](docs/adr/008-card-held-during-3ds.md) |
| One transaction per settlement file, file identified by its hash | [ADR 009](docs/adr/009-settlement-one-transaction-per-file.md) |
| Audit written in `REQUIRES_NEW`; dispute lock order | [ADR 010](docs/adr/010-audit-log-requires-new-and-disputes-lock-order.md) |
| Metrics behind a token, low-cardinality labels | [ADR 011](docs/adr/011-metrics-token-and-low-cardinality.md) |
| Live dashboard over server-sent events | [ADR 012](docs/adr/012-live-updates-sse.md) |

The whole story for an interview, including failure scenarios and the load-test numbers: [docs/INTERVIEW.md](docs/INTERVIEW.md). Performance and the first bottleneck: [docs/PERFORMANCE.md](docs/PERFORMANCE.md).

## Stack

| Layer | Choice |
|---|---|
| Language / build | Java 21, Maven wrapper |
| Framework | Spring Boot 4.2 (Spring Framework 7.1, Spring Security 7.2, Hibernate 7.4, Jackson 3) |
| Data | PostgreSQL 18, Liquibase (YAML changelogs) |
| Cache / rate limits | Redis 8.8 |
| Messaging | Kafka 4.4 in KRaft mode |
| Tests | JUnit 6, AssertJ, Mockito, Testcontainers 2 |
| Dashboard | React 19, TypeScript 7, Vite 8 |

## Run it locally

You need Java 21, Docker Desktop (running) and Node 20.19+.

```bash
# Backend. In the dev profile this also starts Postgres, Redis and Kafka from compose.yaml.
./mvnw spring-boot:run

# Dashboard, in a second terminal
cd dashboard
npm install
npm run dev
```

| What | Where |
|---|---|
| Dashboard | http://localhost:5173 |
| Health | http://localhost:8080/actuator/health |
| Payment state machine (JSON) | http://localhost:8080/api/v1/payment-states |
| Sign up, log in, API keys | http://localhost:5173/#account and `#keys` |
| Swagger UI | http://localhost:8080/swagger-ui |
| Postgres | `localhost:5433`, database/user `payforge`, password `payforge_dev_pwd` |

On Windows PowerShell use `.\mvnw.cmd` instead of `./mvnw`.

## Try the API

```bash
# 1. Create an account (returns accessToken + refreshToken)
curl -s -X POST localhost:8080/api/v1/auth/signup -H "Content-Type: application/json"   -d '{"email":"me@example.com","password":"a-long-password","businessName":"My Shop"}'

# 2. Create an API key with the access token (the secret is shown only in this response)
curl -s -X POST localhost:8080/api/v1/api-keys -H "Authorization: Bearer <accessToken>"   -H "Content-Type: application/json" -d '{"name":"my server"}'

# 3. Call the API as a server
curl -s localhost:8080/api/v1/merchants/me -H "Authorization: Bearer <sk_live_...>"
```

## Test

```bash
./mvnw verify
```

Integration tests start real Postgres, Redis and Kafka in Docker through Testcontainers. Nothing needs to be running beforehand except Docker.

## Layout

```
src/main/java/com/payforge/   one package per feature (auth, payment, webhook, ...)
src/main/resources/           application*.yaml, Liquibase changelogs
src/test/java/com/payforge/   tests; support/ holds the shared Testcontainers setup
dashboard/                    React dashboard
docs/BUILD_PLAN.md            the phases and their acceptance criteria
docs/learning/                one note per phase: what was built, why, interview questions
docs/adr/                     architecture decision records
```

## Documentation

- [Interview guide](docs/INTERVIEW.md): pitches, the twelve decisions, failure scenarios, numbers, limitations
- [Performance](docs/PERFORMANCE.md): load test, first bottleneck
- [Build plan](docs/BUILD_PLAN.md) and [progress](docs/PROGRESS.md)
- [Learning notes](docs/learning/README.md): one per phase, with interview questions
- [Architecture decisions](docs/adr/)
- [API requests](docs/api.http) and the demo: `./scripts/demo.sh` (needs a running server)
- Smoke test for a running server: `./scripts/smoke.sh http://localhost:8080`

## Deploy the demo for free

`docker compose -f compose.demo.yaml up --build` runs the whole thing locally (one container for API and dashboard, Postgres 16, Redis, no Kafka). [docs/deploy.md](docs/deploy.md) explains the free, no-card hosting options (`render.yaml` is a one-click Render blueprint).
