# PayForge: progress

Last updated: 2026-12-07

## Phase status

| Phase | Title | Status | Learning note |
|---|---|---|---|
| 0 | Project setup | Done | [00-setup.md](learning/00-setup.md) |
| 1 | Domain model, schema and the state machine | **Done**, waiting for review | [01-domain-model.md](learning/01-domain-model.md) |
| 2 | Authentication and authorization | Next | |
| 3 | Payments API and the fake acquirer | | |
| 4 | Idempotency | | |
| 5 | Locking and concurrency | | |
| 6 | Transactional outbox and Kafka | | |
| 7 | Webhooks | | |
| 8 | Rate limiting | | |
| 9 | Resilience around the acquirer | | |
| 10 | Fraud rules and 3-D Secure | | |
| 11 | Settlement and reconciliation | | |
| 12 | Audit log and disputes | | |
| 13 | Observability | | |
| 14 | Merchant dashboard | Started early (status page, payment-states screen) | |
| 15 | API docs and the demo | | |
| 16 | Load test | | |
| 17 | Deployment | | |
| 18 | Production verification | | |
| 19 | Final documentation | | |

## Phase 0 acceptance

| Criterion | Result |
|---|---|
| App starts against the compose services | Yes: `./mvnw spring-boot:run` starts Postgres 18, Redis 8.8, Kafka 4.4 and the app |
| `/actuator/health` is UP | Yes (db, redis, liveness, readiness all UP) |
| `./mvnw verify` green | Yes: 7 tests |
| CI green | See the Actions tab of the GitHub repo |

## Phase 1 acceptance

| Criterion | Result |
|---|---|
| A parameterised test of every (from, to) pair against the table | Yes: 169 pairs in `PaymentStatusTests` |
| Illegal transitions throw `IllegalTransitionException` | Yes: every verb in every reachable state in `PaymentTests` (72 combinations) |
| Repository tests with Testcontainers | Yes: 10 tests in `PaymentRepositoryTests` on PostgreSQL 18 |
| `./mvnw verify` green | Yes: 285 tests |

## Versions in use

Spring Boot 4.2.0 · Spring Framework 7.1.0 · Spring Security 7.2.0 · Hibernate 7.4.15 · Jackson 3.1.8 · Liquibase 5.0.4 · Spring Kafka 4.2.0 (kafka-clients 4.4.0) · Lettuce 7.8.0 · PostgreSQL driver 42.7.14 · springdoc-openapi 3.2.1 · Testcontainers 2.0.5 · JUnit 6.1.3 · Lombok 1.18.48 · React 19.3 · Vite 8.4 · TypeScript 7.0

## Changes to the build plan

1. **UI from Phase 0.** The plan put the dashboard in Phase 14. `dashboard/` now exists as a status page and gets a screen whenever a phase adds something you can see (login in Phase 2, payments in Phase 3, …). Phase 14 becomes "complete and polish".
2. **PostgreSQL 18 instead of 19.** The rules say "current major". 19.0 is only weeks old, so 18 was chosen. Say the word and it becomes 19.

## Decisions made in Phase 1 where the plan was unclear (say if you disagree)

1. **A refused refund goes back to `CAPTURED`**, not to `FAILED` as in the reference code (`FAILED` means no money ever moved).
2. **`REFUNDED` does not lead to `SETTLED`.** The plan's diagram can be read as allowing it. To revisit in Phase 11.
3. **`markRefundInitiated()` was added** to the six verbs in the plan. Verbs for `SETTLED` and the dispute states arrive in Phases 11 and 12; `CAPTURE_PENDING` / `PENDING_CONFIRMATION` states arrive in Phases 3 and 9.
4. **`GET /api/v1/payment-states` is public** (the state machine as JSON; it feeds the dashboard screen).

## Open questions for Shubham

1. **The GitHub repos are public.** The kit's instructions assumed a private repo. The two reference PDFs are therefore *not* committed (git-ignored, still on disk). Options: keep it this way, or make the repo private and commit them.
2. **Repo name.** The project is PayForge but the repository is called `payflow`. Rename it on GitHub, or leave it?
3. PostgreSQL 18 or 19 (see above).

## Environment notes (this laptop)

- A local PostgreSQL already uses port 5432, so the compose Postgres is published on **5433**.
- Docker Desktop crashed when Claude Code launched it directly (it could not manage its socket files under `AppData\Local\Docker\run`). Started from the Start menu, or through Explorer, it works.
- Windows reports the time zone as `Asia/Calcutta`, which Postgres 18 rejects. The app and tests force UTC (see the learning note).
