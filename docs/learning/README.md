# Learning notes

One note per phase. Each explains what was built and how a request flows through it, every class and annotation used for the first time, the decisions (with links to the ADRs), what each test proves, **8 to 10 interview questions with model answers**, and ends with five "Check yourself" questions.

How to use them: read a note, close it, and answer its "Check yourself" questions out loud. For a whole-project view start with [../INTERVIEW.md](../INTERVIEW.md).

| Note |
|---|
| [Phase 0: project setup](00-setup.md) |
| [Phase 1: domain model, schema and the state machine](01-domain-model.md) |
| [Phase 2: authentication and authorization](02-auth.md) |
| [Phase 3: payments API and the fake acquirer](03-payments-api.md) |
| [Phase 4: idempotency](04-idempotency.md) |
| [Phase 5: concurrency control](05-concurrency.md) |
| [Phase 6: transactional outbox and Kafka](06-outbox-kafka.md) |
| [Phase 7: webhooks](07-webhooks.md) |
| [Phase 8: rate limiting](08-rate-limiting.md) |
| [Phase 9: resilience around the acquirer](09-resilience.md) |
| [Phase 10: fraud rules and 3-D Secure (simulated)](10-fraud-and-3ds.md) |
| [Phase 11: settlement and reconciliation](11-settlement.md) |
| [Phase 12: audit log and disputes](12-audit-and-disputes.md) |
| [Phase 13: observability](13-observability.md) |
| [Phase 14: the dashboard goes live](14-live-dashboard.md) |
| [Phase 15: API docs and the demo](15-api-docs-and-demo.md) |
| [Phase 16: load test](16-load-test.md) |

Related: [architecture decisions](../adr/), [performance](../PERFORMANCE.md), [progress](../PROGRESS.md).
