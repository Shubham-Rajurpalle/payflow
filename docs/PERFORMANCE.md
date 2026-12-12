# PayForge: performance

How the gateway behaves under load, what gives way first, and why that is the intended behaviour. Method and vocabulary: [learning note 16](learning/16-load-test.md). The script is [`load/k6-payments.js`](../load/k6-payments.js).

## 1. Setup (read this before quoting a number)

| | |
|---|---|
| Machine | Intel Core 7 240H (10 cores, 16 threads), 23.6 GB RAM, Windows 11 |
| Everything on ONE machine | the app (`./mvnw spring-boot:run`, dev profile, Java 21), PostgreSQL 18, Redis 8.8 and Kafka (Docker Desktop), **and the k6 load generator (Docker)**. The load generator competes for the same CPU. |
| Pretend bank | answers after **300 ms** (`payforge.acquirer.fake.latency`, dev profile). A real bank is usually slower and more variable, so absolute numbers below are optimistic. |
| App settings | one instance; bank bulkhead 20 concurrent calls; Hikari pool 10 (default); outbox relay every 0.5 s, batch 100; per-key rate limit raised for the run (otherwise the limiter correctly answers 429) |
| Test | 45 s per run, `constant-arrival-rate`. Scenario **mix**: create + capture a payment. Scenario **contended** at one eighth of that rate: create a payment, then capture it from 10 clients at the same instant. Fresh valid card for every payment. |

These are laptop numbers for finding the first bottleneck, not a capacity promise for production hardware.

## 2. Results

Latency is the `mix` scenario (create and capture requests), in milliseconds. "Shed" means the gateway refused work on purpose (section 3); it is not an error.

| Offered `mix` rate | p50 | p95 | p99 | max | `mix` requests that were refused | Payments shed at authorize | Captures shed (503) | Unexpected errors |
|---|---|---|---|---|---|---|---|---|
| 20 iterations/s (about 45 bank calls/s) | 333 | 351 | 373 | 408 | 0 % | 0 | 0 | 0 |
| 30 iterations/s (about 68 bank calls/s) | 335 | 370 | 675 | 944 | 2.3 % | 132 | 61 | 2 (see below) |
| 30, re-run 1 | 337 | 352 | 372 | 432 | 3.8 % | 90 | 105 | 0 |
| 30, re-run 2 | 335 | 356 | 388 | 488 | 0.9 % | 129 | 26 | 0 |
| 40 iterations/s (about 90 bank calls/s) | 335 | 353 | 417 | 542 | 10.0 % | 480 | 347 | 0 |

Requests answered per second (all scenarios, refusals included): about 61 at the 20/s level, 63 to 88 at the 30/s level, 107 at the 40/s level.

**Contended scenario (the same-payment race): the invariants held in every run.** Never more than one capture won, every answer was 200, 409 or a deliberate 503, and a payment was captured exactly once unless the bank refused. Between 91 and 143 races per run had a winner (10 requests each); for example 143 winners and 1,299 conflicts at 40/s.

**The 2 "unexpected" at 30/s (first run)** were `dial: i/o timeout` from the k6 container to the host: the TCP connection never reached the application (the server log has no error for them). Two re-runs at the same rate had 0. Most likely Docker Desktop's network layer on a loaded laptop; running k6 natively on the load generator machine would remove the doubt. The script now prints the first failing responses so the next occurrence is explained at once.

## 3. The first bottleneck: the bank-call bulkhead

**Evidence.** Up to 20 iterations/s nothing is refused. From 30/s the server log fills with `Bank unreachable while authorizing payment …: Too many calls to the bank are already in progress` (1,540 lines in the server log across the runs of this session), captures start answering `503 acquirer_unavailable`, and the share of refusals grows with the offered rate. The database pool did not look like the limit: a snapshot taken right after each run showed 0 or 1 active connections of 10 and none waiting (a snapshot, not a measurement during the run).

**Why that number.** The bulkhead allows 20 bank calls at once ("Little's law": throughput = concurrency / latency):

```
20 concurrent calls / 0.300 s  =  about 66 bank calls per second
```

Each `mix` iteration makes 2 bank calls (authorize, capture). A `contended` iteration also makes 2 (authorize, and the single capture that wins the row lock; the other nine answer 409 before reaching the bank). So bank calls per second are about `2 x R + 2 x R/8 = 2.25 x R`, and the ceiling is reached at R = 66 / 2.25 = **about 29 iterations per second**. The measurements agree: clean at 20, first refusals at 30, and at 40 the model predicts (90 - 66) / 90 = 26 % of bank calls refused; 480 of 2,025 authorizations (24 %) were.

**What the refusal looks like, and why this is the right behaviour.**
- Latency stays flat. p95 is 350 to 370 ms at every rate, because a refused call returns immediately instead of waiting in a queue. With a queue the p95 would climb without limit while the bank is saturated, and threads, memory and connections would pile up behind it.
- A payment whose authorization was refused is stored as `FAILED` (bank unreachable) and the API still answers 201: the merchant sees the outcome and can create a new payment. Nothing was sent to the bank, so nothing can be charged.
- A capture that was refused answers `503` with "Nothing was changed; please try again": the payment stays `AUTHORIZED`, so the retry is safe.
- An early version of the script tried to capture payments that had been shed at authorization and counted the resulting `409 FAILED -> CAPTURE_PENDING` as errors. That was the state machine correctly refusing an impossible move, and the script's mistake. It now treats a shed payment as shed and checks invariants (never two winners, only 200/409/503) instead of exact counts.

**How to go higher, in order.**
1. Measure the real bank's latency and its own concurrency limit first. The bulkhead exists to respect them.
2. Raise `payforge.acquirer.resilience.max-concurrent-calls` (default 20) only as far as the bank accepts and the database pool (10 connections) can follow.
3. Run more instances: each has its own bulkhead, so two instances double the ceiling (the row locks, idempotency and the outbox are already safe across instances).
4. Do **not** replace the refusal by a wait queue: it moves the failure from "fast and clear" to "slow and everywhere".

## 4. The second pressure point: the outbox relay

At 40 iterations/s the outbox had **450 events waiting and the oldest was 7.8 s old** at the end of the run (`outbox_events_pending`, `outbox_lag_seconds`); at 20 and 30/s it was 0 when the run ended. The backlog drained within seconds after the load stopped, and no event was lost: they sit in the `outbox_events` table until published (that is the point of the outbox).

Why: the relay is one scheduled thread (0.5 s after the previous run ends), claims at most 100 rows per batch and waits for the broker's acknowledgement of each message in turn (`kafka.send(...).get(...)`). State changes (one event each) arrive faster than that at about 90 events/s.

What would help: send the batch asynchronously and wait for all acknowledgements together, raise the batch size, or run a second instance (`FOR UPDATE SKIP LOCKED` already lets several relays work without double publishing). The visible effect today is only latency of side effects: webhooks and the live dashboard lag by those seconds; payment answers are not delayed.

## 5. Not measured

- CPU, memory and garbage collection of the app during the runs (the Prometheus metrics from Phase 13 export JVM and Hikari numbers; only Hikari and thread counts were looked at).
- A real bank, real network latency, a managed database, more than one app instance.
- Runs longer than 45 s (soak test), and the effect of the rate limiter (it was raised for the run on purpose).

## 6. Reproduce

```powershell
./mvnw spring-boot:run "-Dspring-boot.run.arguments=--payforge.ratelimit.plans.STARTER.capacity=1000000 --payforge.ratelimit.plans.STARTER.refill-per-second=1000000"
Get-Content load/k6-payments.js | docker run --rm -i -e HOST=http://host.docker.internal:8080 -e RATE=20 -e DURATION=45s grafana/k6 run --summary-trend-stats="med,p(90),p(95),p(99),max" -
```

Change `RATE` to 30 and 40 to see the bulkhead take over. The thresholds in the script fail the run on any `unexpected` result, so the run is also a correctness check: it exits non-zero at 30 and 40/s because more than 1 % of `mix` requests were refused, which is the capacity signal, not a bug.
