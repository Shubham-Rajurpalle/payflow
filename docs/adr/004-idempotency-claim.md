# ADR 004: idempotency claim with INSERT ... ON CONFLICT, in its own transaction

**Status:** accepted

## Context
Payment requests are retried. Two retries can arrive at the same instant, and a request can crash halfway. We need exactly-once effects without a distributed lock.

## Decision
Claim the key with `INSERT ... ON CONFLICT (merchant_id, idem_key) DO NOTHING RETURNING id`, committed before the action runs. Store a keyed fingerprint (HMAC of method, path, body). Store the response when the action finishes. A background job resolves keys stuck in PROCESSING from the resource's real state.

## Alternatives
- **Insert and catch the unique violation:** breaks inside a transaction (PostgreSQL aborts it). Rejected.
- **Redis `SET NX`:** fast, but a second source of truth that can disagree with the database after a crash. The key must commit atomically with durable state.
- **`SELECT ... FOR UPDATE` then insert:** does not lock a row that does not exist yet.
- **Plain SHA-256 of the body:** brute-forceable for card numbers.

## Consequences
- Needs the unique index and a cleanup job (24 h TTL).
- A crash between the action and storing the response is resolved by looking at the payment, so the replay shows the payment's *current* state, not the original bytes.
- Expensive to reverse: clients depend on the header contract and on 409/422 semantics.
