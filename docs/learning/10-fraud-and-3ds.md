# Phase 10: fraud rules and 3-D Secure (simulated)

## 1. What was built and how a request flows

```
POST /payments
  -> FraudService.assess(merchant, amount, card)      rules from fraud_rules + Redis velocity counters
       score = sum of fired rule scores
       score < 50  ALLOW   -> INITIATED -> PROCESSING -> bank (unchanged since Phase 3)
       50..99      REVIEW  -> INITIATED -> REQUIRES_ACTION + a three_ds_sessions row, response has nextAction
       >= 100      BLOCK   -> INITIATED -> FAILED "blocked_by_risk_rules"; the bank is never called
```
For REVIEW the merchant sends the customer to the challenge (`#3ds/<token>` in the dashboard, `/api/v1/3ds/{token}` in
the API). The customer enters the code (`123456` for the pretend bank). Then:
```
correct code  -> session VERIFIED -> payment REQUIRES_ACTION -> PROCESSING -> bank authorize -> AUTHORIZED / FAILED
3 wrong codes -> session FAILED   -> payment FAILED "3ds_failed"
10 minutes    -> session EXPIRED  -> payment FAILED "3ds_expired"   (the next attempt, or the scheduled job, finds it)
```
Every ending forgets the card (ADR 008). A scheduled `ChallengeCoordinator.reconcile()` finishes any ending whose payment
update was lost to a crash.

### The rule types (`fraud_rules`)
| Type | Fires when | Counter |
|---|---|---|
| AMOUNT_OVER | amount (paise) is above the threshold | none |
| CARD_VELOCITY | the same card was used more than N times in W seconds at this merchant | Redis, key from an HMAC fingerprint of the card |
| MERCHANT_VELOCITY | the merchant created more than N payments in W seconds | Redis |
| BIN_BLOCKLIST | the card number starts with a prefix (the BIN identifies the issuer/programme) | none |

Platform rules (merchant NULL) are seeded by migration 014 and apply to all merchants; merchants add their own through
`/api/v1/fraud/rules`. Every rule has a score; the decision is purely from the total.

## 2. Classes and annotations used for the first time
| Name | What / why |
|---|---|
| `RuleEvaluator` | The decision logic with no I/O (static methods on plain data): every combination is testable in microseconds. |
| `VelocityCounter` + `redis/velocity.lua` | `INCR` and `PEXPIRE` in ONE script: atomic, and a crash can never leave a counter without an expiry. |
| `CardFingerprint` (HMAC-SHA256) | A stable pseudonym of the card for Redis keys; keyed, so it cannot be reversed by trying every card number. |
| `@Transactional(propagation = MANDATORY)` | `FraudService.record` and `ThreeDsService.open` must run inside the transaction that creates the payment: they throw if there is none. |
| `AesGcm` (common.crypto) | One AES-256-GCM implementation, one KEY per purpose (webhook secrets, cards in a challenge). |
| `sealed interface Attempt` | The four ways one code attempt can end; the `switch` in `ChallengeCoordinator` is checked by the compiler. |
| `SELECT ... FOR UPDATE` on the challenge row | Concurrent attempts are serialised: one success at most, and parallel guessing cannot beat the attempt limit. |
| `@TestPropertySource` | Fraud is OFF in the default test profile and switched on only in the fraud/3DS tests. |

## 3. Decisions
- **Order: fraud check, then create.** The check needs no transaction and no payment id; the assessment row is written in the payment's own transaction (`MANDATORY`) so the explanation and the payment exist together. A blocked payment exists as a FAILED payment (merchants see it, support can explain it), not as an HTTP error.
- **Fail open on Redis.** If Redis is down the velocity rules are skipped (warning logged) and the other rules still run: a cache outage must not stop all payments. Compare ADR 006 (credentials fail closed).
- **Fixed window counters**, not sliding windows: cheap and atomic; the cost is that a burst split across two windows is counted as two bursts. A sliding log (sorted set) is the upgrade.
- **Clean results are not stored**; "no row" means "no risk signals" (404 on the assessment endpoint).
- **The challenge and the payment are changed in separate transactions** with a `settled` flag plus a reconcile job, because resuming a payment calls the bank and no bank call may sit inside a transaction. See ADR 008 for how the card is held.
- **`ChallengeCoordinator` sits above both modules**, so `payment` depends on `threeds` (to open) and `threeds` calls `payment` only through the coordinator: the dependencies point one way.
- The 3DS page is public (token = credential). 128-bit random token, 10 minute life, 3 attempts.

## 4. Tests (37 new)
- `RuleEvaluatorTests` (13): the rule matrix with hand-written expected scores and decisions (amount over/not x velocity over/not x BIN), boundaries (exactly on the line does not fire; 49/50/99/100), reasons never contain the card.
- `VelocityCounterTests` (2, real Redis): windows expire; 16 parallel hits get 16 different numbers and the counter always has an expiry.
- `FraudFlowTests` (9): ordinary payment unchanged; large payment challenged and the bank not called; merchant rules scoped to the merchant; card velocity blocks the use that crosses the limit; replay returns the same challenge; capture/void refused while waiting; rule validation and ownership.
- `ThreeDsTests` (13): success authorizes with ONE bank call and the right events and history; the card is encrypted while open and gone after; wrong codes then right; 3 wrong codes fail the payment; **an expired challenge fails the payment (even with the right code) and the bank is never asked**; the scheduled job expires unopened challenges; 4 simultaneous correct codes authorize once; parallel guesses cannot exceed 3 attempts; crash recovery in both directions.
- `PaymentStatusTests` now covers the 16 x 16 transition table including REQUIRES_ACTION.

## 5. Interview questions
1. **Why score rules instead of if/else?** Rules compose: two weak signals can add up to a strong one, and merchants can add rules without code.
2. **Why is the velocity counter a Lua script?** `INCR` then `EXPIRE` from Java can be interrupted between the two, leaving a counter that never expires. One script is atomic.
3. **What is 3-D Secure and who is liable?** An identity check by the card issuer (SMS/app code). When it passes, liability for card-not-present fraud shifts from the merchant to the issuer. That is why a gateway asks for it only when risk is high.
4. **Why a keyed hash (HMAC) for the card fingerprint?** An unkeyed hash of a 16-digit number can be reversed by trying all numbers; with a secret key an attacker who steals Redis cannot.
5. **How do you stop someone brute-forcing the 6-digit code?** Few attempts, enforced under a row lock (parallel guesses are serialised), a 10 minute life, and an unguessable token.
6. **What if the server crashes right after the code was accepted?** The challenge is VERIFIED but not settled; the reconcile job resumes the payment. Every payment step refuses a second move, so repeating is safe.
7. **Why does fraud fail open on Redis but login fails closed?** A false allow costs a small fraud risk on some payments; a false allow on login means unlimited password guessing. Different cost of being wrong.
8. **Fixed vs sliding window?** Fixed is cheap but double-counts nothing and under-counts bursts across a boundary; sliding is precise but costs memory per event.
9. **Why not store the card?** PCI scope; we hold it encrypted only for the life of a challenge and delete it at every ending (ADR 008). Production uses a vault.
10. **Why does a blocked payment return 201 with FAILED, not 4xx?** Same as a declined card: the payment resource was created; its status says what happened. Merchants handle one shape.

## 6. Differences from the reference
The reference had no fraud or 3DS code beyond the idea. Added: scored rules from a table, atomic Redis counters, the REQUIRES_ACTION state, crash-safe challenge settlement, and encrypted holding of the card (ADR 008).

## Check yourself
1. A payment of ₹60,000 is made with a card used twice before today. What score, what decision, what status, and is the bank called?
2. The customer closes the browser and never returns. What fails the payment, when, and with what reason?
3. Two browser tabs submit the correct code at the same moment. What happens to the bank call count?
4. Redis is down during a payment. Which rules still work and which do not?
5. Why does `ThreeDsService` not call the payment module itself?
