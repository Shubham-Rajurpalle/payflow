# PayForge: progress

Last updated: 2026-12-12

## Phase status

| Phase | Title | Status | Learning note |
|---|---|---|---|
| 0 | Project setup | Done | [00-setup.md](learning/00-setup.md) |
| 1 | Domain model, schema and the state machine | Done | [01-domain-model.md](learning/01-domain-model.md) |
| 2 | Authentication and authorization | Done | [02-auth.md](learning/02-auth.md) |
| 3 | Payments API and the fake acquirer | Done | [03-payments-api.md](learning/03-payments-api.md) |
| 4 | Idempotency | Done | [04-idempotency.md](learning/04-idempotency.md), [ADR 004](adr/004-idempotency-claim.md) |
| 5 | Concurrency control | Done | [05-concurrency.md](learning/05-concurrency.md) |
| 6 | Transactional outbox and Kafka | Done | [06-outbox-kafka.md](learning/06-outbox-kafka.md), [ADR 005](adr/005-outbox-polling-relay.md) |
| 7 | Webhooks | Done | [07-webhooks.md](learning/07-webhooks.md), [receiver guide](webhooks.md) |
| 8 | Rate limiting | Done | [08-rate-limiting.md](learning/08-rate-limiting.md), [ADR 006](adr/006-rate-limit-redis-failure-policy.md) |
| 9 | Resilience around the acquirer | Done | [09-resilience.md](learning/09-resilience.md) |
| 10 | Fraud rules and 3-D Secure | Done | [10-fraud-and-3ds.md](learning/10-fraud-and-3ds.md) |
| 11 | Settlement and reconciliation | Done | [11-settlement.md](learning/11-settlement.md) |
| 12 | Audit log and disputes | Done | [12-audit-and-disputes.md](learning/12-audit-and-disputes.md) |
| 13 | Observability | Done | [13-observability.md](learning/13-observability.md) |
| 14 | Merchant dashboard | Done | [14-live-dashboard.md](learning/14-live-dashboard.md) |
| 15 | API docs and the demo | Done | [15-api-docs-and-demo.md](learning/15-api-docs-and-demo.md), [api.http](api.http) |
| 16 | Load test | Done | [16-load-test.md](learning/16-load-test.md), [PERFORMANCE.md](PERFORMANCE.md) |
| 17 | Deployment | **Waiting for the owner** | [deploy.md](deploy.md): free-tier package (Dockerfile, `compose.demo.yaml`, `render.yaml`) is ready and was run locally; the hosting sign-ins are the owner's |
| 18 | Production verification | **Prepared** | `scripts/smoke.sh` (22 checks, passes locally; exits non-zero on failure) and `.github/workflows/smoke.yml` (daily, dormant until the repo variable `SMOKE_BASE_URL` is set). Acceptance ("passes against prod") needs Phase 17 |
| 19 | Final documentation | Done, live URL pending | [README](../README.md) (pitch, Mermaid diagram, decisions), [INTERVIEW.md](INTERVIEW.md), [learning index](learning/README.md). Add the live URL to the README after Phase 17 |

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

## Phase 2 acceptance

| Criterion | Result |
|---|---|
| 401 for no token / an invalid token | Yes: `SecurityTests` (none, garbage, forged signature, expired), as ProblemDetail JSON |
| 404 for another merchant's payment | Yes: `PaymentOwnershipTests` (and the body is identical to a missing payment) |
| Refresh rotation: an old refresh token is rejected | Yes: `AuthFlowTests`, plus reuse revokes the whole session and a 10-thread race lets exactly one through |
| A revoked API key is rejected | Yes: `ApiKeyTests` |
| `./mvnw verify` green | Yes: 331 tests |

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

## Working mode (changed 2026-12-07)

Shubham asked for all phases to be built back to back without stopping for review, stopping only if something would cost real money. So the "stop after each phase" rule in CLAUDE.md is not applied; each learning note ends with a "Check yourself" section holding the five questions instead.

## Decisions made in Phase 2 where the plan was unclear (say if you disagree)

- JWT library: Spring Security's own `spring-security-oauth2-jose` (Nimbus) instead of the reference's JJWT.
- Refresh tokens also detect reuse (a used token presented again revokes the whole session). The plan only asked for rotation.
- API keys cannot create, list or revoke API keys; only a dashboard login can.
- API-key secrets are stored as SHA-256 and looked up by that hash (migration 006 adds the unique index). The reference compared with BCrypt on every request.
- A minimal `GET /api/v1/payments/{id}` was added now, because the acceptance test "404 for another merchant's payment" needs an endpoint. Phase 3 builds the rest.
- The dashboard keeps the refresh token in `localStorage` (reasons in `dashboard/src/session.ts` and ADR 003).
- Left for later: login rate limiting (Phase 8), refresh-token cleanup job (Phase 11), Redis cache for API-key lookups (Phase 8).

## Open questions for Shubham

1. **The GitHub repos are public.** The kit's instructions assumed a private repo. The two reference PDFs are therefore *not* committed (git-ignored, still on disk). Options: keep it this way, or make the repo private and commit them.
2. **Repo name.** The project is PayForge but the repository is called `payflow`. Rename it on GitHub, or leave it?
3. PostgreSQL 18 or 19 (see above).

## Environment notes (this laptop)

- A local PostgreSQL already uses port 5432, so the compose Postgres is published on **5433**.
- Docker Desktop crashed when Claude Code launched it directly (it could not manage its socket files under `AppData\Local\Docker\run`). Started from the Start menu, or through Explorer, it works.
- Windows reports the time zone as `Asia/Calcutta`, which Postgres 18 rejects. The app and tests force UTC (see the learning note).

## Deployment (done after Phase 9)

- `Dockerfile` (dashboard + API in one image), `compose.demo.yaml`, `render.yaml`, [docs/deploy.md](deploy.md), profile `demo`.
- In-process event transport (ADR 007) so no Kafka is needed on free hosting; migration 013 adds a `uuidv7()` look-alike for Postgres 16/17 and orders the outbox by a sequence.
- Verified locally: image builds, runs in a 512 MB limit on Postgres 16, signup -> API key -> payment -> activity feed all work.
- NOT done yet (needs the owner's sign-in): the actual Render/Neon/Upstash account steps.

## What only the owner can do (no card, no spending)

1. Deploy the demo: follow [deploy.md](deploy.md) (Render Blueprint, or Neon + Upstash + a Docker host). Stop if any step asks for a card.
2. In the GitHub repository, Settings > Secrets and variables > Actions > Variables: add `SMOKE_BASE_URL` (the live URL). Optionally `SMOKE_WEBHOOK_URL` (a free public receiver such as webhook.site). The daily smoke test then starts running by itself; run it once by hand from the Actions tab.
3. Put the live URL in the README and record the first smoke result here.

## Open items

- CI for the Phase 13 commit (`e953df5`) failed once on the backend job; the same code passed in the next commit and locally (727 tests). The job log needs a GitHub login to read, so the failing test was not identified. The workflow now reports failing tests as annotations; if it recurs the name will be visible.
- Load test: 2 requests in one 30/s run failed with a TCP connect timeout between the k6 container and the host (never reached the app); not reproduced in two re-runs. See [PERFORMANCE.md](PERFORMANCE.md).
