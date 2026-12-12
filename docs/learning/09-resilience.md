# Phase 9: resilience around the acquirer

## 1. What was built

```
PaymentService -> ResilientAcquirerClient (@Primary) -> FakeAcquirer
                  Bulkhead -> Retry -> CircuitBreaker -> TimeLimiter -> the call
PendingResolver (every 15 s) -> acquirer.status(reference) -> settles PROCESSING / CAPTURE_PENDING / VOID_PENDING / REFUND_INITIATED
```

| Protection | What it does here | Why |
|---|---|---|
| **Time limit** (5 s) | Stop waiting; throws `AcquirerTimeoutException` = UNKNOWN outcome | A bank that never answers must not hold our threads. We stopped waiting; we do not know what the bank did. |
| **Retry**, only `AcquirerUnavailableException`, 3 attempts | Connection refused: the request never reached the bank | Safe: nothing happened, and the same reference makes even a doubt harmless. **Never** on timeout (a second capture could charge twice) and never on a decline (an answer). |
| **Circuit breaker** (window 20, judge after 10, open at 50 %, open 30 s, 3 trial calls) | When the bank is failing, stop calling it and refuse at once | A dead bank otherwise makes every request wait for its timeout, exhausting threads and connections ("cascading failure"). Only timeouts and unavailable count; declines do not. |
| **Bulkhead** (20 concurrent) | Extra concurrent calls are refused immediately | A slow bank makes calls pile up; the limit keeps the rest of the application alive. |
| **Resolver job** | For operations stuck in a pending state, ask `status(reference)` and record the answer | Settles unknown outcomes without ever re-sending: Approved -> success; Declined -> refusal; no record -> never arrived. |

The mapping into the existing payment flow (Phase 3, unchanged):
- circuit open / bulkhead full -> `AcquirerUnavailableException` -> authorize: FAILED `acquirer_unavailable`; capture/void/refund: revert + **503** with Retry-After. Nothing was sent, so this is certain.
- time limit -> `AcquirerTimeoutException` -> stay pending, **202**; the resolver settles it.

### Why a decorator
`ResilientAcquirerClient` implements `AcquirerClient` and wraps another one. `PaymentService` never knows. A real bank client would sit where `FakeAcquirer` is. `@Primary` makes Spring inject the wrapper wherever `AcquirerClient` is asked for.

### Resolver rules
- No transaction is open while the bank is asked.
- Each settling step locks the payment row (Phase 5) and requires the payment to still be pending; a second resolver (or a client retry racing) gets `IllegalTransitionException` and skips. So any number of instances may run it.
- "Bank has no record" is treated as "never arrived": authorization -> FAILED (`no_response_from_bank`); capture/void/refund -> back to the previous state with a refusal reason, and the merchant may try again.
- It also produces the outbox events (webhooks, activity feed) for what it settles, because it uses the same transaction steps.

## 2. Classes and annotations used for the first time

| Name | What / why |
|---|---|
| Resilience4j `CircuitBreaker`, `Retry`, `Bulkhead`, `TimeLimiter` + `decorateCallable` | Plain libraries (no Spring starter, so no coupling to a Boot version); each wraps a `Callable`. |
| `recordException(predicate)`, `retryExceptions(...)` | Decide exactly which outcomes count as failure and which are retried. |
| `CallNotPermittedException`, `BulkheadFullException` | Thrown by the breaker/bulkhead; translated at our boundary into `AcquirerUnavailableException`. |
| `@Primary` | When several beans fit, this one wins. |
| `@Qualifier("fakeAcquirer")` | Picks the wrapped bean by name. |
| `@Profile({"dev","demo"})` on a nested controller | The bank "remote control" does not exist in production. |
| Virtual-thread executor | Cheap threads for blocking calls; the bulkhead (not thread count) limits the load. |
| `findByStatusInAndUpdatedAtBefore` (derived query + `Limit`) | The resolver's work list. |

## 3. Decisions
- **Bulkhead outside Retry**: one slot per request across its attempts. **Breaker inside Retry**: every attempt is judged; an open circuit is not retried.
- Declines never count against the breaker.
- Timeouts count against the breaker (they are the clearest sign a bank is sick) but are never retried.
- Test profile: the breaker's window is huge so integration tests (which use failing cards on purpose in one shared application) never open it; it is tested alone in `ResilientAcquirerClientTests`.
- Library choice: Resilience4j core modules rather than Spring Retry / `@CircuitBreaker` annotations: explicit and unit-testable decoration order.

## 4. Tests (20)
Unit (12, lambda bank): unavailable retried then succeeds; gives up after N; **timeout never retried for authorize, capture, void and refund (bank called exactly once)**; decline not retried; slow bank abandoned at ~150 ms as a timeout; **circuit opens, then 20 calls are refused in < 500 ms without touching the bank**; open circuit not retried; declines never open it; half-open trial then CLOSED; failing trial reopens; **bulkhead refuses the 3rd concurrent call instantly**; status goes through the same protection. Integration (8, real DB, fake bank cards): each unknown outcome settles correctly (auth approved/lost, capture, void, refund incl. totals), **bank saw each operation once**, fresh operations untouched until old enough, repeated runs add no events, **4 resolvers at once settle 6 payments exactly once**.

## 5. Interview questions
1. **What is a cascading failure and how do breakers help?** One slow dependency exhausts threads/connections in callers, which then fail their callers. A breaker fails fast and gives the dependency room to recover.
2. **Describe circuit breaker states.** CLOSED (calls pass, failures counted), OPEN (calls refused for a wait time), HALF_OPEN (a few trial calls; success -> CLOSED, failure -> OPEN).
3. **When is a retry safe?** When the operation is idempotent or provably did not happen: connection refused before sending. Never blindly after a read timeout of a money-moving call.
4. **What is the difference between a timeout and a failure?** A failure is known (nothing happened / bank said no). A timeout is unknown: the bank may have done it.
5. **How do you settle an unknown outcome?** Query by the idempotency reference, read-only; record what the bank says; never re-send.
6. **Bulkhead: why?** Isolate resources so one slow dependency cannot take all threads (named after ship compartments).
7. **Why do declines not open the circuit?** They are healthy responses; counting them would turn a wave of insufficient-funds cards into an outage.
8. **Why a decorator for this?** Cross-cutting policy in one place, transparent to callers, replaceable; no scattered try/catch.
9. **Decoration order?** Outermost first: Bulkhead, Retry, CircuitBreaker, TimeLimiter; explain each placement.
10. **What can still go wrong?** The bank's `status()` may itself be unavailable (resolver retries later); a merchant sees 202 for a while (documented); `status()` must be reliable by contract.

## 6. Differences from the reference
Resolver asks `status` instead of leaving pending forever; retries restricted to provable non-delivery; breaker records only infrastructure failures; bulkhead; dev "bank simulator" with a dashboard card.

## Check yourself
1. A capture times out. Walk through what the customer, the merchant and the database see in the next minute.
2. Why must the retry only cover `AcquirerUnavailableException`?
3. The circuit is OPEN and a merchant captures a payment. What does the API answer and what is the payment's status afterwards?
4. Why is it safe to run the resolver on two servers at once?
5. What would happen to the test suite if the breaker's thresholds were the production ones?
