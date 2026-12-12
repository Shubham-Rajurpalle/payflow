# ADR 007: A second event transport (in-process) for small deployments

Status: accepted (Phase 9 follow-up, deployment)

## Context
Since Phase 6 an event travels: business transaction -> `outbox_events` row -> relay -> **Kafka** -> two consumers
(activity feed, webhook dispatcher). Free hosting offers Postgres and Redis, but no Kafka broker, and a broker is far too
heavy for a 512 MB container. We still want a public, clickable demo of everything else.

## Decision
Put an interface, `EventTransport`, between the relay and the pipe, with two implementations chosen by
`payforge.outbox.transport`:
- `kafka` (default, used in dev, test and prod): unchanged behaviour, one topic keyed by payment id, consumer groups.
- `inprocess` (the `demo` profile): the relay calls each `EventHandler` directly, each in its own transaction.

The consumers' logic moved into `EventHandler` classes that do not know about Kafka; thin `@KafkaListener` classes
(only present with the `kafka` transport) feed them.

## Alternatives
- **Run Kafka in the container** (KRaft, single node): needs ~1 GB and is a second process to supervise. Rejected.
- **Pay for a hosted Kafka**: money, which is off limits for this project.
- **Postgres LISTEN/NOTIFY or polling the table from the consumers**: a third mechanism to maintain and test.
- **Remove Kafka from the project**: loses the thing an interviewer will ask about most.

## Consequences
- The guarantees do not change: still at-least-once (the relay marks an event published only after every handler
  succeeded), still idempotent handlers (`processed_events`), still per-payment order (the relay claims in `seq` order).
- What the in-process transport does NOT give: independent consumer speed (a slow handler slows the relay) and replay
  from the log. Fine for a demo; production keeps Kafka.
- A new test (`InProcessTransportTests`) runs the whole flow without Kafka, including the redelivery-after-crash case.
- Migration 013 also orders the relay by a sequence instead of the UUID: v7 UUIDs generated in one millisecond are not
  guaranteed to be in insert order across sessions, a sequence is.
