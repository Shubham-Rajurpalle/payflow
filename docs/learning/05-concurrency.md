# Phase 5: concurrency control

## 1. What was built
Two requests touching the same payment at the same moment (different Idempotency-Keys, so idempotency cannot help) must not both win.

- Every step that changes a payment loads it with `SELECT ... FOR UPDATE` (`PESSIMISTIC_WRITE`): `PaymentRepository.findByIdAndMerchantIdForUpdate` / `findByIdForUpdate`.
- Each transaction first runs `SET LOCAL lock_timeout = <ms>` (`PaymentProperties.lockTimeout`, 3 s; 700 ms in tests). A request that cannot get the lock in time fails with **409 `payment_busy`** instead of hanging.
- `@Version` stays as the backstop (`ObjectOptimisticLockingFailureException` -> 409 `concurrent_update`).
- Refund steps lock the **payment** row (not only the refund row): the payment holds the running total that all refunds share.

### Why the lock does not cause a slow bank to stall everything
The lock is held only by the short transactions of Phase 3 (start step, finish step). The bank call sits between them with **no transaction and no lock**. While a capture is at the bank the payment is `CAPTURE_PENDING`, which is what stops a competing request, not a held lock. Two mechanisms, two jobs:

| Mechanism | Protects | Duration |
|---|---|---|
| Row lock (`FOR UPDATE`) | the read-check-write of one step | milliseconds |
| Pending state (`CAPTURE_PENDING`, `REFUND_INITIATED`) | the whole bank round trip | seconds, survives crashes |

### Consequence you can observe
Ten parallel captures: exactly one 200, nine 409 (the losers wait for the lock, re-read `CAPTURED`, and get the illegal-transition answer). Parallel refunds: while one is at the bank the payment is `REFUND_INITIATED`, so overlapping ones get 409; how many succeed depends on timing, but `amount_refunded_paise` always equals the sum of succeeded refunds and never exceeds the captured amount.

## 2. Annotations and classes used for the first time

| Name | What / why |
|---|---|
| `@Lock(LockModeType.PESSIMISTIC_WRITE)` on a `@Query` | Adds `FOR UPDATE`. Must run inside a transaction. |
| `SET LOCAL lock_timeout` | Hibernate's PostgreSQL dialect cannot add a timeout to `FOR UPDATE` (only NOWAIT / SKIP LOCKED), so PostgreSQL's own setting is used. `LOCAL` = until this transaction ends; cannot leak to the next user of a pooled connection. |
| `PessimisticLockingFailureException` | Spring's translation of the lock-timeout error; mapped to 409. |
| `@Version` | Optimistic lock: `UPDATE ... WHERE version = ?`; zero rows means someone else changed it. |
| `ExecutorService` + `CountDownLatch` | Tests release all threads at the same instant so they really overlap. |

## 3. Decisions: pessimistic or optimistic?
Optimistic locking detects a conflict at commit, after the work, and the loser gets an error that says nothing about *why*. On a payment row, contention is real (retries, double clicks, webhooks) and the loser must see the new state. Pessimistic: the loser waits, re-reads, and fails with the correct business error. Cost: waiting holds a pooled connection, hence the short lock timeout.

## 4. Tests (`PaymentConcurrencyTests`, 4)
10 parallel captures -> one capture, bank called once, one history row; capture vs void race -> exactly one winner; parallel refunds -> totals consistent, never over-refunded, nothing left PENDING; a held row lock makes a request wait ~700 ms then answer 409 `payment_busy`, with nothing sent to the bank, and the next attempt succeeds.

## 5. Interview questions
1. **Explain a lost update.** Two transactions read balance 100, both write 100-30; one change is lost. Fix: locking or version checks.
2. **Optimistic vs pessimistic: when each?** Optimistic for low contention and cheap retries; pessimistic when conflicts are likely or the loser needs the new state.
3. **What does `FOR UPDATE` do to a reader of the same row?** Plain SELECT still reads (MVCC); another `FOR UPDATE`/UPDATE waits.
4. **Why a lock timeout?** Waiting threads hold pool connections; unbounded waits turn one slow transaction into an outage.
5. **How is lock ordering related to deadlocks?** Always lock payment before refund (same order everywhere); inconsistent order lets two transactions each hold what the other wants.
6. **Why is the bank call not inside the locked section?** A seconds-long call would hold the lock and a DB connection; the pending state protects that window instead.
7. **Why keep `@Version` if you lock?** Defence in depth: a code path that forgets the lock still cannot silently overwrite.
8. **Why does one of ten parallel captures get 200 and the rest 409, not 200?** The state machine; capture is not idempotent without a key, and the others see `CAPTURED`.
9. **What is `SET LOCAL` and why not `SET`?** `LOCAL` is scoped to the transaction; plain `SET` would persist on the pooled connection.
10. **How would you test a race deterministically?** Hold the lock in one thread via a latch and assert the other times out (done), or release many threads together and assert invariants, not exact counts.

## Check yourself
1. Which two mechanisms protect a capture, and what does each cover?
2. Why do parallel refunds not always produce three successes for 3 x 30,000 on 100,000?
3. What happens to a request that waits for the lock longer than the timeout?
4. Why does the refund finish step lock the payment first?
5. Why is the lock timeout a number from configuration spliced into SQL and not a bind parameter, and why is that safe?
