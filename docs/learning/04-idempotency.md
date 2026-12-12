# Phase 4: idempotency

## 1. What was built

`Idempotency-Key` header on every state-changing payment call (create, capture, void, refund). Send the same key twice and the work happens once; the second call gets the stored answer back with `Idempotent-Replayed: true`.

Why it exists: networks lose *responses*. A client that never saw the answer to "charge ₹499" cannot know if the charge happened, so it sends it again. Without a key the customer pays twice.

### Request flow

```
controller -> IdempotencyService.execute(merchant, key, method, path, body, action)
  1. validate key (required, 1-100 chars of A-Z a-z 0-9 _ . : -)
  2. fingerprint = HMAC-SHA256(secret, "METHOD path\n body-json")
  3. INSERT ... ON CONFLICT (merchant_id, idem_key) DO NOTHING RETURNING id     (own transaction, committed)
       row created  -> we own the key -> run action -> store response (COMPLETED) -> return
       row existed  -> read it:
            fingerprint differs      -> 422 idempotency_key_reused
            COMPLETED                -> replay stored status/body/Location
            PROCESSING               -> 409 idempotency_in_progress + Retry-After: 1
            FAILED                   -> one caller wins an UPDATE ... WHERE status='FAILED', runs again
            expired                  -> delete it, claim again
```

| Piece | Where |
|---|---|
| Table with `UNIQUE (merchant_id, idem_key)` | migration `009` |
| All SQL (plain JdbcTemplate) | `idempotency/IdempotencyStore` |
| The algorithm | `idempotency/IdempotencyService` |
| Recovery + cleanup jobs | `idempotency/IdempotencyMaintenance` (`@Scheduled`) |
| Module boundary | `IdempotentResourceResolver` interface, implemented by `payment/PaymentPendingResolver` |

### Two known issues, fixed
- **Issue 1:** the reference code inserted the key and *caught* the unique-violation inside the business transaction. In PostgreSQL a failed statement aborts the whole transaction, so the "catch" can never continue. Here the claim is its own committed statement and a conflict is not an exception at all: `ON CONFLICT DO NOTHING` returns zero rows.
- **Issue 2:** the key is unique **per merchant**, and a fingerprint of the request is stored, so reusing a key for a different request is rejected (422) instead of silently returning an unrelated answer.

### What is stored and what is not
- Only **responses** are stored. A thrown error (404, 409, 422) marks the key `FAILED` so the client may retry with the same key: such errors depend on the state *now*, they are not facts to replay.
- The fingerprint is an **HMAC with a server secret**, not plain SHA-256. A create-payment body contains a 16-digit card number, and a plain hash of so small a space can be brute-forced. The response body stored for replay contains only brand + last 4.
- If the process dies after the action ran but before the response was stored, the key stays `PROCESSING`. After 5 minutes the recovery job looks at the payment's real state and completes the key with it, so the retry gets 200/202 with the current payment rather than a second charge.

## 2. Annotations and classes used for the first time

| Name | What / why |
|---|---|
| `INSERT ... ON CONFLICT DO NOTHING RETURNING id` | Atomic "create if absent". The database's unique index is the lock; no application-level race. `RETURNING` yields zero rows on conflict. |
| `JdbcTemplate` (not JPA) here | JPA cannot express ON CONFLICT or "UPDATE ... WHERE status = X and look at the row count". |
| `@Repository` + class-level `@Transactional` on the store, none on the service | Each store call commits on its own, so the claim is visible to other requests before the action starts. |
| `@Scheduled` + `@EnableScheduling` | Without `@EnableScheduling` the annotation is silently ignored. Switched off in tests with `payforge.scheduling.enabled=false` via `@ConditionalOnProperty`. |
| `Mac` / `HmacSHA256` | Keyed hash. |
| `ResponseEntity<JsonNode>` | The stored body is replayed as JSON; the live body is serialized once and read back so both paths return identical bytes. |
| `uuidv7()` | Built into PostgreSQL 18; time-ordered ids like ADR 002. |
| Partial index `WHERE status = 'PROCESSING'` | The recovery job only looks at those rows; the index stays tiny. |
| Interface in `idempotency`, implementation in `payment` | Dependency inversion keeps the arrow pointing payment -> idempotency. |

## 3. Decisions
- Header required on writes (400 if missing) rather than optional: an optional key protects only careful clients.
- 24 h TTL, cleanup hourly. Stripe uses the same.
- Idempotency covers the *whole controller action*, including the bank call. That is safe because the action is itself crash-safe (Phase 3 pending states).

## 4. Tests (`IdempotencyTests`, 15)
Header required / malformed; repeat replays and the bank is called once; same key + other body -> 422; same key on another payment path -> 422; keys isolated per merchant; repeated capture replays instead of 409 (a *new* key gets 409); errors are retryable; a timeout answer (202) is replayed without a second bank call; in-progress -> 409 + Retry-After; fingerprint/body contain no card number or CVV; **20 parallel requests with one key create exactly one payment**; stuck key resolved from real state; stuck-before-anything key released; expired keys are reusable and cleaned up.

## 5. Interview questions
1. **What is idempotency and why do payments need it?** Repeating a request has the same effect as sending it once. Retries after lost responses are inevitable; without it they double-charge.
2. **Why `UNIQUE (merchant_id, idem_key)` and not unique on the key?** Merchants choose their own keys; two merchants using `order-1` must not collide or see each other's responses (also a data leak).
3. **How do two simultaneous requests with one key behave?** The unique index lets exactly one INSERT win. The other sees PROCESSING and gets 409 + Retry-After, or the stored answer if the first finished.
4. **Why not catch the unique-violation exception?** Inside a transaction PostgreSQL marks it aborted after any error; every later statement fails. `ON CONFLICT DO NOTHING` has no error.
5. **Why store a request fingerprint?** To detect a key reused for a different request (a client bug) instead of returning a wrong answer.
6. **Why HMAC rather than SHA-256?** The input contains low-entropy secrets (card numbers); an unkeyed hash can be brute-forced from a database leak.
7. **What if the server crashes after charging but before saving the response?** Key stays PROCESSING; the recovery job inspects the payment and completes the key; the client's retry gets the payment's current state.
8. **Why aren't error responses cached?** A 409 or 404 reflects the state at that moment; replaying it after the state changed would be wrong.
9. **Why no `@Transactional` on `IdempotencyService`?** The claim must commit *before* the action, and the response must be stored in a separate step; one big transaction would hide the claim from concurrent requests.
10. **Idempotency vs optimistic locking?** Idempotency de-duplicates *the same logical request*; locking orders *different* requests on the same row (Phase 5).

## 6. Differences from the reference
Unique per merchant; HMAC fingerprint of method+path+body; `ON CONFLICT` instead of exception handling; recovery job for crashed requests; errors retryable.

## Check yourself
1. Draw the three transactions of a first-time request. Where would a crash leave what?
2. Why does the same key on `/payments/A/capture` and `/payments/B/capture` fail?
3. A client retries after a 409 `idempotency_in_progress`. What should it send, and what will it get?
4. Why does the replayed 201 for a timed-out payment come back as 202?
5. What would break if `claim` ran inside the business transaction?
