# Phase 3: payments API and the fake acquirer

## 1. What was built

| Piece | Where |
|---|---|
| Endpoints `POST /payments`, `GET /payments/{id}`, `GET /payments` (cursor), `POST /payments/{id}/capture`, `/void`, `/refunds`, `GET /payments/{id}/refunds`, `/history` | `payment/PaymentController` |
| The rule "bank call is never inside a DB transaction" | `PaymentService` (no `@Transactional`) + `PaymentTransactions` (one short transaction per step) |
| The bank interface and its pretend implementation | `acquirer/AcquirerClient`, `FakeAcquirer`, `TestCard` |
| New states `CAPTURE_PENDING`, `VOID_PENDING` | `PaymentStatus` |
| Refund entity, running total on the payment, DB check that refunds never exceed the amount | `Refund`, migrations 007 + 008 |
| Cursor pagination with our own `PageResponse` | `common/web/Cursor`, `PageResponse`, `PaymentRepository` |
| Dashboard screen to create, capture, void, refund, view history | `dashboard/src/PaymentsPage.tsx` |

### The three-part shape of every bank operation (known issue 8)

```
create:   tx: INITIATED→PROCESSING, commit
          bank.authorize(...)              ← no transaction open
          tx: →AUTHORIZED   or   →FAILED(reason)

capture:  tx: AUTHORIZED→CAPTURE_PENDING, commit
          bank.capture(...)
          tx: →CAPTURED     or   →AUTHORIZED (bank refused)

refund:   tx: payment→REFUND_INITIATED + Refund(PENDING), commit
          bank.refund(...)
          tx: Refund SUCCEEDED + payment REFUNDED/PARTIALLY_REFUNDED   or   Refund FAILED + payment back
```

If the process crashes between the parts, the payment is left in the pending state, which says exactly which bank question is unanswered.

### Three outcomes of a bank call

| What happens | Exception / result | What we do |
|---|---|---|
| Bank answers yes / no | `Approved` / `Declined` (a sealed interface) | Record it |
| Request never reached the bank | `AcquirerUnavailableException` | Nothing happened: authorize → FAILED; capture/void/refund → back to the previous state, **503 + Retry-After** |
| Request sent, no answer | `AcquirerTimeoutException` | **Unknown outcome.** Stay pending, return **202 Accepted**, never retry, never FAILED. `acquirer.status(reference)` resolves it later (Phase 9 job) |

The *reference* (`capture:<paymentId>`, `refund:<refundId>`) is our id for the operation at the bank. The fake bank is idempotent per reference, like a real one, so a later re-send cannot charge twice.

### Test cards

`TestCard` maps card numbers to behaviours (decline, insufficient funds, timeout where the bank DID approve, timeout where it never saw the request, refused capture, refused refund...). Listed publicly at `GET /api/v1/test-cards` and in the dashboard drop-down.

## 2. Annotations and classes used for the first time

| Name | What it does / why here |
|---|---|
| `sealed interface AcquirerResult` + `switch` over records | The compiler forces every `switch` to handle `Approved` and `Declined`; no `default`. Alternative: boolean `approved` + nullable fields (reference) can hide a missing case. |
| `@Profile({"dev","test","demo"})` | The fake bank bean exists only there. Under `prod` the app has no `AcquirerClient` and fails to start rather than approve fake payments. |
| `@ConfigurationProperties` + `@DefaultValue` on a record | Typed fake-bank settings (`latency`, `failureRate`, `timeoutRate`). |
| `ConcurrentHashMap.computeIfAbsent` | Atomic per key: the fake bank decides each reference exactly once even under concurrency. |
| `volatile` fields | Knobs changed by one thread and read by others. |
| `TransactionSynchronizationManager.isActualTransactionActive()` | Turns "never call the bank in a transaction" into a runtime guard with a test. |
| Why `PaymentTransactions` is a separate bean | `@Transactional` works through a proxy; calling a method of the *same* class bypasses it (self-invocation) and the annotation silently does nothing. |
| `save()` vs managed entities | On an entity already loaded in the transaction, do not call `save()`: with a `@Version` field Spring Data uses `merge()`, which here tried to insert an empty copy of the new history row (found by a failing test). Dirty checking writes changes at flush; `flush()` just forces it early. |
| `@Max(Payment.MAX_AMOUNT_PAISE)` | Known issue 3: `1_00_000L * 100` = ₹1,00,000 (the reference's `10_000_00L` was ₹10,000). Test pins both edges. |
| `@LuhnCheck`, `@Valid` on a nested record | Card-number check digit; `@Valid` is what makes validation descend into `card`. |
| `Limit` (Spring Data) | Passes `LIMIT n` to a derived query. |
| Keyset pagination (`id < :cursor ORDER BY id DESC`) | Fast at any depth and stable while new rows arrive. OFFSET pagination re-reads skipped rows and repeats/skips rows when data changes. We fetch `limit+1` rows to know `hasMore` without a COUNT. |
| `ResponseEntity` with `.location(...)` | Status depends on the outcome (201/202/200); `Location` says where the new resource is. |
| `ObjectOptimisticLockingFailureException` → 409 | A lost `@Version` race is a conflict, not a server error. |
| `toString()` overrides on `CardDetails`, `CardRequest` | Records print every field; card numbers must never reach a log. |

## 3. Decisions

- **Two new states, `CAPTURE_PENDING` and `VOID_PENDING`**, mirroring `PROCESSING` and `REFUND_INITIATED`. The independent copy of the table in `PaymentStatusTests` was updated by hand (that is its purpose).
- **202 Accepted for unknown outcomes**, 201/200 otherwise. A declined card is **201** with status FAILED: the payment resource exists.
- **A refused capture/void → 422** `capture_declined`, payment back to AUTHORIZED. A refused refund is not an error: the refund exists with status FAILED (201).
- **Refund total is stored on the payment** (`amount_refunded_paise`) next to a CHECK constraint, so "how much is left" is one row read. Phase 5 puts a lock on that row.
- **Card data:** only brand and last 4 are stored; the number and CVV live in memory for one request.
- The fake bank forgets everything on restart; a real bank is the durable record.

## 4. Tests (458 in total, 127 new)

| Class | Proves |
|---|---|
| `FakeAcquirerTests` | Every test card; idempotent per reference; `status()`; both kinds of timeout look identical to the caller but differ in `status()`; knobs; card never printed |
| `PaymentApiTests` | Happy path of every endpoint; card never stored/returned; decline; validation (all bad fields listed); ₹1,00,000 limit on both edges; full/partial refunds add up; **refund over the remaining amount rejected**; **illegal transitions → 409**; ownership on all write endpoints; API key drives the whole flow |
| `PaymentBankFailureTests` | **Timeouts leave the payment pending (not FAILED) and the bank is called exactly once**; pending state blocks everything else; refused capture → 422 + back to AUTHORIZED; unreachable bank → FAILED/503; **the guard that fails if the bank is called inside a transaction** |
| `PaymentListTests` | Pages walk all rows with no gaps/repeats; a new payment between pages does not shift them; scoped by merchant; status filter; bad cursor/limit → 400; our own shape, not Spring's `Page` |

## 5. Interview questions

1. **Why not call the bank inside the `@Transactional` method?** A bank call takes 100 ms to seconds. The transaction would hold a pooled connection and a row lock all that time, so a slow bank stalls the whole app. Worse, if the bank had charged and our transaction then rolled back, we would have no record of it. So: commit a pending state, call the bank outside, commit the result.
2. **The capture call times out. What state is the payment in and why?** `CAPTURE_PENDING`. The bank may have captured; retrying risks a double charge, FAILED risks telling the merchant they were not paid. We answer 202 and resolve later with `status(reference)`.
3. **What is the difference between a timeout and "connection refused"?** Refused: the request was never delivered, so nothing happened and a retry is safe. Timeout: delivered (maybe), answer lost, outcome unknown.
4. **How do you make a retry to the bank safe?** An idempotency reference that the bank honours: same reference, same single effect, and a status query by reference.
5. **Why keyset pagination?** Constant cost at any depth (index range scan) and stable when rows are inserted; OFFSET costs grow with depth and shift.
6. **Why return our own `PageResponse`?** Spring's `Page` JSON shape is not a stable contract and needs a COUNT query.
7. **Why does a declined card return 201?** The payment was created; the decline is data inside it. 4xx would mean the *request* was wrong.
8. **Why is `PaymentTransactions` a separate class?** Self-invocation bypasses the transactional proxy.
9. **Why a sealed interface for the bank result?** Exhaustive `switch` checked by the compiler.
10. **How do you prevent refunding more than was captured?** Entity check (`refundableAmountPaise`), the state machine, and a database CHECK constraint as the last line. Under concurrency the row lock arrives in Phase 5.

## 6. Differences from the reference

| Reference | Here |
|---|---|
| Boolean `AcquirerResponse(approved, authCode, ...)` | Sealed `Approved`/`Declined` |
| Simulator keyed on the last digits of the *amount*, random `Thread.sleep` | Keyed on the *card number* (like Stripe), idempotent per reference, `status()` for unknown outcomes, configurable latency/failure/timeout rates |
| `AUTHORIZED → CAPTURED` directly | via `CAPTURE_PENDING`, committed before the bank call |
| `@Max(10_000_00L)` (₹10,000) | `MAX_AMOUNT_PAISE = 1_00_000L * 100` |
| Spring `Page` | `PageResponse` + opaque cursor |
| `idempotencyKey` in the body | Header, in Phase 4 |

## Check yourself

1. Walk through a capture whose response is lost. What is in the database at each moment, and what would go wrong if capture were one big transaction?
2. Why does `Payment.markRefundInitiated` check the state before the amount?
3. Why was calling `save()` on an already-loaded payment a bug, and how did a test reveal it?
4. A merchant asks "how many pages are there?" Why can't cursor pagination answer that cheaply, and is that acceptable?
5. Why is the fake bank restricted to `dev`, `test` and `demo` profiles?
