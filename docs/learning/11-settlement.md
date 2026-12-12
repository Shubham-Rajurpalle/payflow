# Phase 11: settlement and reconciliation

## 1. What was built and how it flows

```
capture commits          -> settlement_records row  PENDING  (expected amount, due date = today)   [same transaction]
02:00 UTC nightly job    -> SettlementFeed.fileFor(yesterday)   (the pretend bank writes the file from its own captures)
                         -> SettlementReconciler.reconcile(file, day)
                              parse + validate (header, trailer, totals)  -> bad file: REJECTED batch, nothing applied
                              insert batch (sha256 UNIQUE)                -> seen before: return the old result
                              each file line:
                                 expected, same amount   -> MATCHED          + payment SETTLED + event payment.settled
                                 expected, other amount  -> AMOUNT_MISMATCH  (payment untouched)
                                 not expected            -> IN_FILE_ONLY
                              PENDING and due, not in file -> IN_DB_ONLY
GET /api/v1/settlements/report | /records   (a merchant sees only its own records)
```
The file (`SettlementFileFormat`): `reference,acquirer_ref,amount_paise,fee_paise,net_paise` lines plus a
`#TRAILER,<rows>,<total>` line. The fake bank charges a 2 % fee. With "problems" switched on it pays the first capture
100 paise short, leaves the second out, and adds one line for a payment nobody made: exactly the three troubles a real
file has.

The five statuses: PENDING (waiting), MATCHED, AMOUNT_MISMATCH, IN_DB_ONLY (we are owed it, the bank did not list it),
IN_FILE_ONLY (the bank paid something we do not know).

## 2. Classes and annotations used for the first time
| Name | What / why |
|---|---|
| `SettlementFileFormat` | The contract between bank and us: the same class writes (bank side) and reads (our side). Validates before applying. |
| `SettlementFeed` / `FakeSettlementFeed` | "Where the file comes from": an interface so a real SFTP client can replace the pretend bank. |
| `INSERT ... ON CONFLICT (file_sha256) DO NOTHING RETURNING id` | The database decides which of several concurrent runs owns a file. |
| `SELECT ... FOR UPDATE` per record | A record cannot be decided by two runs at once. |
| `@Transactional(propagation = MANDATORY)` on `expect` | The expectation exists in the capture's transaction or not at all. |
| `Payment.markSettledIfPossible()` | Returns false instead of throwing: an exception crossing a `@Transactional` boundary marks the OUTER transaction rollback-only even if you catch it, which would undo the whole batch. |
| `ObjectProvider<SettlementFeed>` | The job starts even when no feed bean exists (production without a bank connection) and says so, instead of failing startup. |
| `@Scheduled(cron = ..., zone = "UTC")` | Nightly at 02:00 UTC; the cron string is a property. |
| `@Profile({"dev","demo"})` on a nested controller | "Run settlement now" exists only where there is a pretend bank. |

## 3. Decisions
See [ADR 009](../adr/009-settlement-one-transaction-per-file.md): one transaction per file, files identified by SHA-256,
validation first, decided lines never re-decided.

Also: **a SETTLED payment can still be refunded** (new transitions SETTLED -> REFUND_INITIATED and REFUND_INITIATED ->
SETTLED). Without it every refund after the first nightly run would fail with 409, which is wrong for a real product.
A refused refund must return the payment to where it was (CAPTURED, PARTIALLY_REFUNDED or SETTLED), so
`markRefundRefused` now reads the status the refund started from out of the status history instead of guessing from the
refunded total.

## 4. Tests (12 new + updated matrix)
- The expectation is created by the capture with the right amount and due date; an authorized-only payment is not expected.
- **Acceptance:** a file with the three troubles gives exactly 3 MATCHED, 1 AMOUNT_MISMATCH, 1 IN_DB_ONLY, 1 IN_FILE_ONLY; only the matched payments become SETTLED, each with exactly one `payment.settled` event.
- The merchant report: counts, gross 345,000, fees 6,900, net 338,100 paise; another merchant's data is untouched and invisible.
- **Re-running the same file changes nothing** (same batch id returned, one event per payment); 4 simultaneous runs apply the file exactly once.
- A later, corrected file settles only the late payment and skips the four lines already decided; a mismatch is never auto-fixed.
- Corrupt files (no trailer, wrong total, bad number, wrong header) are REJECTED and change nothing; the good file still works afterwards.
- A payment refunded in full before payout is MATCHED but stays REFUNDED; a settled payment can be partly refunded; a refused refund on a settled payment returns it to SETTLED.
- `PaymentStatusTests` now covers the two new transitions.

## 5. Interview questions
1. **What is reconciliation and why do it?** Comparing our records with the bank's. Systems disagree through lost messages, timeouts, fees and bugs; reconciliation is the only place the truth is checked against an outside party.
2. **How do you make a nightly job idempotent?** Give the input a stable identity (file hash), claim it with a unique constraint, apply it in one transaction, and make each step refuse to be repeated.
3. **Why match by reference rather than by amount?** Amounts collide. The bank echoes the reference we sent, so the match is exact.
4. **What is the difference between IN_DB_ONLY and IN_FILE_ONLY and what do you do about each?** We are owed money the bank did not list (chase the bank) vs the bank paid something we did not expect (find out who; maybe fraud or a missing capture).
5. **Why is a mismatch never fixed automatically?** Money differences need a human decision; automatic fixing hides bank errors and fraud.
6. **Why validate the whole file before applying any of it?** A truncated file would otherwise settle the first half and report the rest as "missing", creating false alarms and wrong states.
7. **Why can't a Java `try/catch` around a `@Transactional` call save an outer transaction?** The proxy marks the shared transaction rollback-only when the exception passes through; the commit then fails. Return a value instead.
8. **What happens if two instances run the job at 02:00?** One inserts the batch row, the other gets no row back from `ON CONFLICT DO NOTHING RETURNING` and reports "already processed".
9. **How would you scale this to a million lines?** Process in chunks of a few thousand, each chunk idempotent per reference, with a progress marker; stream-parse the file instead of reading it whole.
10. **How are refunds handled in settlement?** Simplified here: the file settles the gross capture. Real banks net refunds off a later payout; ADR 009 lists this as a known simplification.

## 6. Differences from the reference
The plan had a fake CSV and a job. Added: file validation with a trailer, the SHA-256 batch identity, late-file matching, a settled->refund path, and expectations created inside the capture transaction (so nothing can be captured and forgotten).

## Check yourself
1. The bank's file lists a capture for ₹1,200 but we expected ₹1,300. What status, what happens to the payment, and who fixes it?
2. The job crashes after settling 40 of 100 lines. What state is the database in, and what does the next run do?
3. The same file is delivered again an hour later. What does the reconciler return and what does it change?
4. Why is the settlement expectation written inside the capture transaction and not by a scheduled scan of captured payments?
5. A settled payment is refunded and the bank refuses. What status does the payment return to, and how does the code know?
