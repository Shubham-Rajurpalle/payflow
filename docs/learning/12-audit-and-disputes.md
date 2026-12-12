# Phase 12: audit log and disputes

## 1. What was built and how a request flows

**Audit.** `@Auditable("PAYMENT_CAPTURE")` on a service method. A call goes: controller -> *audit proxy* -> (transaction proxy) -> method. When the method returns or throws, the aspect writes one `audit_logs` row: when, who (dashboard session / API key / anonymous, with the id), what, which resource, SUCCESS or FAILURE with the error code, client IP and a short safe detail. `GET /api/v1/audit-logs` shows a merchant its own trail, newest first, optionally filtered by action.
Audited: payment create/capture/void/refund, API key create/revoke, webhook endpoint create/delete, delivery replay, fraud rule create/delete, signup, login, and every dispute step.

**Disputes.**
```
bank notification (id dp_123)         POST /api/v1/dev/disputes/open  (dev/test/demo stand-in for the bank)
  -> INSERT disputes OPEN (respond_by = now + 7 days)  ON CONFLICT (external_id) DO NOTHING   <- same notification twice = one dispute
  -> payment CAPTURED | PARTIALLY_REFUNDED | REFUNDED | SETTLED  ->  DISPUTED   (event payment.disputed; refunds now refused)
merchant   POST /api/v1/disputes/{id}/evidence   (OPEN only, before respond_by)  -> SUBMITTED
bank       decide WON  (needs SUBMITTED)   -> payment DISPUTE_WON    (event payment.dispute_won)
           decide LOST                      -> payment DISPUTE_LOST   (event payment.dispute_lost)
job (every 15 min): OPEN and past respond_by -> LOST (payment DISPUTE_LOST)
```

## 2. Classes and annotations used for the first time
| Name | What / why |
|---|---|
| `@Aspect`, `@Around` | An aspect is code that runs around other code. `@Around` receives a `ProceedingJoinPoint`; `proceed()` runs the real method. We time the outcome and rethrow whatever it threw. |
| `@Retention(RUNTIME)` / `@Target(METHOD)` on `@Auditable` | RUNTIME so the aspect can read the annotation while the program runs; METHOD so it cannot be put somewhere meaningless. |
| `@Order(HIGHEST_PRECEDENCE)` | Makes the audit layer the outermost: outside the transaction proxy, so it sees a failing COMMIT too. |
| SpEL (`SpelExpressionParser`, `StandardEvaluationContext`) | `#paymentId`, `#request.amountPaise()`, `#result.id()` evaluated against the call's arguments and result. |
| `AopUtils.getMostSpecificMethod`, `AnnotatedElementUtils` | Find the annotation on the real class even though the bean is a proxy. |
| `@Transactional(propagation = REQUIRES_NEW)` | Suspends the current transaction and commits the audit row on its own. |
| `spring-boot-starter-aspectj` | In Boot 4 the AspectJ annotations and auto-proxying come from this starter. |
| `AspectJProxyFactory` (tests) | Builds a proxy around a plain object so the aspect is unit-tested without Spring. |
| Partial unique index (`... WHERE status IN ('OPEN','SUBMITTED')`) | "One unfinished dispute per payment", enforced by the database. |
| `INSERT ... SELECT ... ON CONFLICT DO NOTHING RETURNING id` | Builds the dispute from the payment row (merchant, amount) and claims the bank's id atomically. |

## 3. Decisions
See [ADR 010](../adr/010-audit-log-requires-new-and-disputes-lock-order.md).
A lesson from the build: binding the annotation as an advice parameter (`@annotation(auditable)`) failed with "JoinPointMatch was NOT bound" on class proxies; looking the annotation up from the method is simpler and has no such moving part.
Also: a dispute on someone else's payment must look exactly like a missing payment. The first version checked ownership after the insert, so a payment that already had a dispute answered 409 instead of 404 and leaked its state; the ownership test now lives inside the `INSERT ... SELECT`.

## 4. Tests (30 new)
- Aspect unit tests: success row with resource and detail, failure row with error code and the same exception rethrown, unexpected exception recorded by class name only (never its message), a broken audit writer never breaks the business call, a bad expression gives null, unannotated methods untouched.
- Integration: API key creation audited with the secret nowhere in the table; a failed void (409, rolled back) leaves a FAILURE row; unknown payment -> FAILURE not_found; API-key calls attributed to the key; failed login recorded without e-mail or password; a merchant reads only its own trail.
- Disputes: WON and LOST lifecycles move the payment and emit one event each; cannot win without evidence, verdict replay is idempotent and a different verdict is 409; refunds refused while disputed; authorized payment cannot be disputed and nothing is left behind; amount above payment rejected and rolled back; partly refunded payment disputable; evidence after the deadline and twice refused; the job loses only unanswered disputes; same notification twice and four at once = one dispute and one event; two different disputes at once = exactly one wins; another merchant's dispute is invisible (404 everywhere); evidence text never copied into the audit log.

## 5. Interview questions
1. **Why REQUIRES_NEW for the audit row?** With REQUIRED it joins the business transaction and is rolled back with it, erasing the failure you most want to see.
2. **Why is the audit writer a separate bean?** `@Transactional` is applied by a proxy; a call from inside the same object skips the proxy and the annotation does nothing.
3. **What is an aspect and what are its limits?** Cross-cutting code applied around methods through a proxy. Only calls entering from another bean are intercepted; private/self-invoked/final methods are not.
4. **Why is the audit aspect ordered outermost?** To observe the final outcome including commit-time failures.
5. **How do you stop secrets leaking into an audit log?** Never copy exception messages or request bodies; allow only explicitly chosen SpEL fields; test that known secrets are absent from the whole table.
6. **How do you make "open a dispute" idempotent?** The bank's dispute id is a unique key; `ON CONFLICT DO NOTHING` plus returning the existing row makes retries and races harmless.
7. **Why catch the unique violation outside the transaction?** A constraint violation aborts the PostgreSQL transaction it occurred in; you cannot continue in it, you can only roll back and report.
8. **Why one unfinished dispute per payment, and where is that enforced?** A partial unique index and the state machine; two layers because either alone has gaps (the state machine is code, the index is data).
9. **What is a deadlock and how does the lock order avoid it?** Two transactions each holding a lock the other needs. If everyone locks dispute then payment, nobody can wait on a lock in the opposite direction.
10. **What happens to money in a lost dispute?** The bank takes it back; we mark DISPUTE_LOST. Real systems also adjust the next payout and may charge a dispute fee; both are simplified here.

## 6. Differences from the reference
Added: an idempotency key per bank notification, ownership inside the insert, a partial unique index, the 15-minute expiry job, `payment.disputed / dispute_won / dispute_lost` webhook events, and the rule that a dispute can only be won with evidence. Not built: a signed inbound webhook from a real bank (no bank exists); documented in ADR 010.

## Check yourself
1. A capture fails with a 500 halfway through. Is there an audit row, which outcome does it show, and why does it survive the rollback?
2. Two copies of the same bank notification arrive at the same millisecond. Walk through what each does and how many disputes and events result.
3. Why can a merchant who submitted evidence still be marked LOST, and who decides?
4. A SETTLED payment is disputed and then WON. Which statuses did it pass through, and which transitions in `PaymentStatus` allow that?
5. Why must the audit aspect never throw when the audit insert fails, and what is the cost of that choice?
