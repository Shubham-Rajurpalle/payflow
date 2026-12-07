# ADR 001: Modular monolith, packaged by feature

**Status:** accepted (Phase 0)

## Context

PayForge has many concerns (merchants, auth, payments, idempotency, outbox, webhooks, fraud, settlement, disputes). We must choose how the code is split and deployed before the first feature is written, because moving later is expensive.

## Decision

One Spring Boot application, one deployable jar, one database. Inside it, **one package per feature** (`payment`, `webhook`, `auth`, …). A package talks to another only through that package's public service class, never through its repositories or entities.

## Alternatives considered

| Option | Why not |
|---|---|
| Microservices from day one | Every call between features becomes a network call that can time out. A payment touching payments + idempotency + outbox would need distributed transactions or sagas before there is a product. One developer cannot operate ten services. |
| Monolith packaged by layer (`controller`, `service`, `repository`) | Every feature is smeared across all packages, everything must be `public`, and nothing stops `webhook` code from reaching into payment tables. Splitting a feature out later means untangling the whole codebase. |

## Consequences

- A state change and its outbox row can share **one local database transaction**. This is the main reason: the outbox pattern in Phase 6 depends on it.
- Simple to run, debug and deploy: one process, one log stream.
- The boundaries are only a convention until something enforces them. If they start to leak we add ArchUnit or Spring Modulith tests.
- If one feature ever needs to scale alone (webhook delivery is the likely one), it already has a narrow public API and talks to the rest through Kafka events, so it can be lifted out.
