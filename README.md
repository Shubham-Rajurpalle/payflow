# PayForge

A payment gateway (think Razorpay or Stripe) that merchants integrate with through a REST API. Built phase by phase as a learning and portfolio project: every decision is written down in `docs/`.

**Status:** Phase 16 of 19 is done (auth, API keys, payments API with a fake bank, refunds, idempotency keys, row locking, outbox + Kafka events, signed webhooks, rate limiting, resilient bank calls, fraud rules and 3-D Secure, settlement and reconciliation, audit log and disputes, metrics and tracing, live dashboard, API docs and a demo script, a load test with a written bottleneck analysis). See [docs/PROGRESS.md](docs/PROGRESS.md).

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

- [Build plan](docs/BUILD_PLAN.md)
- [Progress](docs/PROGRESS.md)
- [Learning notes](docs/learning/)
- [Architecture decisions](docs/adr/)

Architecture diagram, live URL and the full decision list arrive in Phase 19.

## Deploy the demo for free

`docker compose -f compose.demo.yaml up --build` runs the whole thing locally (one container for API and dashboard, Postgres 16, Redis, no Kafka). [docs/deploy.md](docs/deploy.md) explains the free, no-card hosting options (`render.yaml` is a one-click Render blueprint).
