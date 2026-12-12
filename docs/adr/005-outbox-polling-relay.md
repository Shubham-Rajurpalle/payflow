# ADR 005: transactional outbox with a polling relay (not CDC)

**Status:** accepted

## Context
Payment state changes must reach other components (webhooks, activity feed, later settlement) reliably and in order per payment, without a distributed transaction between PostgreSQL and Kafka.

## Decision
Write events to `outbox_events` inside the business transaction. A scheduled relay claims pending rows with `FOR UPDATE SKIP LOCKED`, publishes to Kafka keyed by payment id with `acks=all` and an idempotent producer, then marks them published. Delivery is at least once; consumers de-duplicate with `processed_events`.

## Alternatives
- **Debezium / CDC on the outbox table:** lower latency and no polling, but needs Kafka Connect, a replication slot and operational care. Revisit if latency or table churn demands it; the table design is compatible.
- **Publish after commit (`@TransactionalEventListener`):** loses events on a crash between commit and publish.
- **Kafka transactions + DB:** no atomic commit across the two systems.
- **Listen to Kafka only (event sourcing):** a much bigger redesign.

## Consequences
- Latency of about one poll interval per event of a payment.
- Duplicates are normal; every consumer must be idempotent.
- The outbox table grows: published rows need periodic deletion (a later housekeeping job).
