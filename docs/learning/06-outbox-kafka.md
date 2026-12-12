# Phase 6: transactional outbox and Kafka

## 1. What was built

Every payment state change now also writes an **event row** in the same database transaction. A relay publishes those rows to Kafka. A consumer turns them into a per-merchant activity feed (and in Phase 7 the webhook dispatcher is a second consumer of the same events).

```
POST /capture
  tx 1: AUTHORIZED -> CAPTURE_PENDING                                   (no event: not a result yet)
  bank call (no transaction)
  tx 2: CAPTURE_PENDING -> CAPTURED   +  INSERT outbox_events(...)      <- both or neither
                                   |
OutboxRelay (every 500 ms)         v
  BEGIN; SELECT ... FOR UPDATE SKIP LOCKED; kafka.send(key=paymentId).get(); UPDATE ... PUBLISHED; COMMIT
                                   |
Kafka topic payforge.payment-events (3 partitions)
                                   |
ActivityConsumer (group dashboard-notifier)
  tx: INSERT processed_events (ON CONFLICT DO NOTHING) -> if new: INSERT merchant_activity
```

Events: `payment.authorized`, `payment.failed`, `payment.captured`, `payment.voided`, `refund.succeeded`, `refund.failed`. The message is an envelope `{id, merchantId, type, createdAt, data}`; `data` is the same JSON the API returns. `id` (the outbox row id) is what consumers de-duplicate on.

### Why an outbox at all
A database and Kafka cannot commit together. Publish after commit and a crash loses the event (customer paid, nobody told). Publish before commit and a rollback sends an event for something that never happened. Writing the event as a **row** makes "state changed" and "event exists" one atomic fact; delivery becomes a retryable background job. Cost: delivery is **at least once**, so consumers must tolerate duplicates.

### Guarantees
| Property | How |
|---|---|
| No lost event | the row is in the same transaction as the change |
| No double publishing between instances (known issue 9) | `FOR UPDATE OF e SKIP LOCKED`: a second relay skips rows another has claimed |
| Order per payment | key = paymentId (known issue 5; the merchant id would make hot partitions) -> same partition; plus the claim query never takes an event while an EARLIER pending event of the same payment exists |
| Duplicates are harmless | `processed_events (consumer, event_id)` primary key, written in the consumer's own transaction |
| Poison event does not block forever | after `max-attempts` (10) -> `FAILED` + `log.error("ALERT ...")`; later events of that payment then move on |
| Backoff | `next_attempt_at = now + base * 2^(attempts-1)`, capped at 5 minutes |

### Kafka settings
`acks=all` (broker confirms after all in-sync replicas), `enable.idempotence=true` (broker drops the producer's own duplicate retries), consumer `enable-auto-commit=false` and `auto-offset-reset=earliest`. The relay waits for each ack (`send(...).get(timeout)`).

## 2. Annotations and classes used for the first time

| Name | What / why |
|---|---|
| `@Transactional(propagation = MANDATORY)` | `OutboxService.record` and `ProcessedEvents.firstTime` throw if called without a running transaction: a safety net against writing an event outside the business transaction. |
| `FOR UPDATE SKIP LOCKED` | Row-level claim for work queues. `OF e` limits the lock to the outer table (the `NOT EXISTS` sub-select must not lock). |
| `TransactionTemplate` | Programmatic transaction for the relay loop (a self-called `@Transactional` method would bypass the proxy). |
| `KafkaTemplate<String,String>` and `ProducerRecord` | Sending with headers (`event-id`, `event-type`). |
| `@KafkaListener(topics, groupId)` | Subscribes a method to a topic. The **group id** names the consumer's saved position; two groups each get every message. |
| `NewTopic` + `TopicBuilder` | `KafkaAdmin` creates the topic at startup. |
| `@ConditionalOnProperty` | Scheduler off in tests so tests drive the relay themselves. |
| `jsonb` column + `?::jsonb` | Payload stored as binary JSON (queryable), bound as text and cast. |
| Awaitility (`await().during(...)`) | Waiting for asynchronous effects without `Thread.sleep`; `during` asserts a condition **stays** true. |

## 3. Decisions (and the alternative: CDC)
- **Polling relay (500 ms)** over **change data capture (Debezium)**. CDC reads the database write-ahead log, has lower latency, and puts no polling load on the table, but needs Kafka Connect + a replication slot + an extra service to run. For this size, a poller is far simpler to operate and to explain. The outbox table is the same in both designs, so we can switch later without touching the producers.
- **One event per payment per relay batch.** The "no earlier pending event" rule means a payment's 3 events leave in 3 runs (~1.5 s worst case). Strict order was worth more than latency here; the loop `publishAll()` keeps going until nothing is due.
- **Holding a transaction while calling Kafka** is acceptable in the relay (unlike the bank in the payment flow): no request waits on those rows and the held lock is exactly the claim.
- **Events only for results,** not for the `*_PENDING` steps. An unknown outcome produces its event later, when it is settled (Phase 9).

## 4. Tests (`OutboxTests`, 9, real Kafka via Testcontainers)
One event per state change in order; payload equals the API JSON and refund events carry the refund; declined -> only `payment.failed`; rejected request (409) leaves no event; recording outside a transaction fails; relay publishes in order, same key -> same partition, rows marked, nothing re-published; **4 relays racing over 12 payments -> exactly 24 messages, no duplicates, order kept**; **crash between publish and mark -> 4 messages on the topic but the consumer's feed still has 2 rows** (verified by temporarily removing the de-duplication: the test then fails); feed is per merchant, newest first, needs login; **poison event -> retried, parked FAILED after 3 attempts (test config), later events of that payment blocked until then**.

## 5. Interview questions
1. **What is the dual-write problem?** Writing to a DB and a broker in one operation without a shared transaction: one can succeed and the other fail.
2. **How does the outbox solve it?** The event is a row in the business transaction; a separate relay delivers it with retries.
3. **Which delivery guarantee does it give?** At least once. Exactly-once *effect* needs idempotent consumers.
4. **Why must consumers be idempotent, and how are they here?** The relay can crash after Kafka acked but before marking; the row is sent again. `processed_events` PK + same-transaction effect.
5. **What does `SKIP LOCKED` do and why not plain `FOR UPDATE`?** Plain makes a second relay wait (and then re-claim after commit); SKIP LOCKED lets it take other rows, so instances share the work without double-sending.
6. **Why is the key the payment id?** Messages with the same key go to the same partition, which gives per-payment order; the merchant id would funnel a big merchant into one partition (hot partition).
7. **What does Kafka guarantee about order?** Only within a partition. Hence the key; hence the "no earlier pending event" rule for retries.
8. **`acks=all` and idempotent producer: what do they add?** Durability across in-sync replicas; no duplicates from the producer's own retries.
9. **What is a poison message and what do you do with it?** One that can never succeed. Cap retries, park it as FAILED, alert, do not let it block the rest.
10. **Outbox polling vs Debezium?** CDC: lower latency, no polling, more infrastructure. Polling: simplest, tolerable latency. Same table either way.

## 6. Differences from the reference
Key = payment id; `SKIP LOCKED` claim; ordering rule; poison handling; envelope with event id; consumer de-duplication table; Kafka-backed activity feed (UI) instead of a stub.

## Check yourself
1. Where exactly can the system crash so that a duplicate message appears? What stops it having an effect?
2. Why does the claim query have a `NOT EXISTS` on earlier pending events?
3. Why is the consumer's `@Transactional` essential for `processed_events`?
4. A merchant sees "captured" in the feed 2 seconds after clicking. Which components added that delay?
5. What would break if the event were written after the transaction committed?
