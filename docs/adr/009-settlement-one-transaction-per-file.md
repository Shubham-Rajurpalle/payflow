# ADR 009: Reconciling a settlement file: one transaction per file, identified by its SHA-256

Status: accepted (Phase 11)

## Context
Every night the bank sends a file saying what it paid out. We compare it with what we expected and mark matching
payments SETTLED. The job can crash half way, can be started twice at the same moment (two instances, or a
person re-running it), and can receive the same file again tomorrow. Whatever happens, no payment may be settled
twice, no line half-applied, no corrupt file partly believed.

## Decision
1. **One expectation per capture**, written in the transaction that commits the capture (`SettlementService.expect`,
   propagation MANDATORY, `ON CONFLICT (reference) DO NOTHING`). There is never a captured payment we do not expect, nor an
   expectation for a capture that was rolled back.
2. **A file is identified by the SHA-256 of its text** (`settlement_batches.file_sha256 UNIQUE`). The batch row is inserted
   with `ON CONFLICT DO NOTHING RETURNING id`: whoever gets the id processes the file; everyone else is told "already
   processed" and receives the earlier result. The database, not application code, decides.
3. **The whole file is one transaction.** All records, the payments' SETTLED transitions and their outbox events commit
   together. A crash rolls the batch row back too, so the file can simply be run again.
4. **A file is validated before anything is read into the database** (header, five fields per line, net = amount - fee,
   no duplicate references, trailer row count and total). A cut-off or corrupt file is stored as a REJECTED batch and
   applies nothing.
5. **Decided lines are never re-decided.** A line for a record already MATCHED / AMOUNT_MISMATCH / IN_FILE_ONLY is skipped. A
   record that was IN_DB_ONLY (the bank was late) CAN still be matched by a later file.

## Alternatives
- **Per-line transactions with a "processed up to line N" marker**: smaller locks for huge files, but a crash leaves a
  half-applied file and needs resume logic. A good upgrade when files reach hundreds of thousands of lines (process in
  chunks of a few thousand, each chunk idempotent by reference).
- **A distributed lock (Redis) so only one instance runs the job**: another moving part, and a lock can expire while the
  work continues. The unique file hash gives the same guarantee for free.
- **Matching by amount and date instead of a reference**: ambiguous (two payments of the same amount). The bank echoes our
  reference, so matching is exact.

## Consequences
- Re-running is always safe; the cost is one long-ish transaction per file (row locks held until it commits).
- A mismatch is never auto-corrected: it stays AMOUNT_MISMATCH until a human resolves it (no resolution UI yet).
- Refunds: the file settles the gross capture. A payment fully refunded before the payout is MATCHED but stays REFUNDED
  (the state machine forbids SETTLED after REFUNDED). In real life the bank nets refunds off a later payout.
