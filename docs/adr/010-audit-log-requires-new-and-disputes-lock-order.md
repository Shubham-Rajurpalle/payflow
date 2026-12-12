# ADR 010: Audit rows in their own transaction; disputes move payment and dispute together

Status: accepted (Phase 12)

## Context
Two promises have to hold. (1) The audit log must record what was attempted even when the attempt failed and its
transaction rolled back: a log that only shows successes hides exactly what an investigator looks for. (2) A dispute
and its payment must never disagree: no DISPUTED payment without a dispute, no dispute whose payment did not move.

## Decision
**Audit**
1. `@Auditable` marks a method; `AuditAspect` (`@Around`, `@Order(HIGHEST_PRECEDENCE)`) wraps it and writes the row after the call returns or throws.
2. The row is written by a separate bean, `AuditWriter`, with `@Transactional(REQUIRES_NEW)`: its own connection, its own commit, independent of any rollback around it. It is a separate bean because `@Transactional` works through a proxy and a call inside the same class would bypass it.
3. The aspect is the outermost layer, outside the `@Transactional` proxy of the audited service. It therefore sees the final outcome, including a failure that only appears at COMMIT.
4. A failure to write the audit row is logged as an ALERT and never changes what the caller receives (the business result or exception is returned untouched).
5. The annotation carries SpEL expressions for resource id and details. Authors must keep secrets out of them; the aspect never copies a raw exception message (only the error code of a `DomainException`, or the class name of anything else).
6. `audit_logs` has no foreign keys: it must outlive what it describes and must never be the reason a business write fails.

**Disputes**
7. Opening a dispute inserts the dispute row (keyed by the BANK's id, `ON CONFLICT DO NOTHING`) and then moves the payment to DISPUTED in the same transaction. Failure of the second rolls back the first.
8. Lock order is always dispute row, then payment row. Opening takes only the payment row (the dispute row does not exist yet).
9. At most one unfinished dispute per payment, enforced by a partial unique index (`WHERE status IN ('OPEN','SUBMITTED')`) and, independently, by the payment state machine (DISPUTED has no transition back to DISPUTED).
10. The facade `DisputeService` is not transactional; it turns the index violation into a 409 after the failed transaction has ended (a constraint failure dooms its own transaction, so it cannot be caught inside it).
11. A dispute unanswered at `respond_by` is lost by a scheduled job, one transaction per dispute, re-checking status under the lock.

## Alternatives
- **Audit in the same transaction**: simplest, but a rollback would erase the failure row. Rejected.
- **Audit by Kafka/outbox**: durable and decoupled, but asynchronous: a crash between the action and the event loses the audit. A synchronous `REQUIRES_NEW` insert is smaller and good enough until the audit volume justifies a queue.
- **Audit inside every service method by hand**: no aspect, no magic, but forgotten calls and noisy code. The annotation makes "is this audited?" visible at the method.
- **Hibernate Envers**: audits entity changes, not intent ("who attempted what"); no failures, no IP.
- **Dispute as a payment status only**: loses the evidence, the deadline and the amount.

## Consequences
- Every audited call costs one extra small commit (and a second database connection for a moment: keep the pool larger than the number of threads that can be inside an audited call at once, or the pool can be exhausted by calls that each wait for a second connection).
- The audit row is written AFTER the business transaction, so a crash in between loses one row. Acceptable here; a regulator-grade log would write an "attempt" row first.
- The real bank's notification channel (a signed webhook into PayForge) is not built: only the service entry point and a dev/test/demo simulator exist. A signed endpoint would reuse `WebhookSignature`.
