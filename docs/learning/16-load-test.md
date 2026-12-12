# Phase 16: load test

A feature list says what the gateway *can* do. A load test says what it does when many clients arrive at once, and, more usefully, **which part gives way first**. The numbers and the hardware are in [docs/PERFORMANCE.md](../PERFORMANCE.md); this note explains the method.

## 1. What was built and how it runs
`load/k6-payments.js` runs two scenarios at the same time against one merchant's API key:

| Scenario | What each iteration does | What it proves |
|---|---|---|
| `mix` | create a payment, then capture it (2 requests) at a **fixed arrival rate** | latency percentiles and throughput of the normal path |
| `contended` | create one payment, then capture it from **10 clients at the same instant** | **never more than one capture wins** and every answer is 200, 409 or an honest 503: the row lock and state machine hold under a real race. (Normally exactly one wins; if the bank bulkhead refuses a capture with 503, the payment stays AUTHORIZED and a later request may win, so the script checks the invariant, not an exact count.) |

```powershell
# server (dev profile), per-key rate limit raised so the limiter does not answer 429 to the test itself
./mvnw spring-boot:run "-Dspring-boot.run.arguments=--payforge.ratelimit.plans.STARTER.capacity=1000000 --payforge.ratelimit.plans.STARTER.refill-per-second=1000000"
# load (k6 in Docker; the script has no remote imports, so it works offline)
Get-Content load/k6-payments.js | docker run --rm -i -e HOST=http://host.docker.internal:8080 -e RATE=20 -e DURATION=45s grafana/k6 run -
```

## 2. Things learned for the first time
| Idea | Why it matters here |
|---|---|
| **Open vs closed model.** `constant-arrival-rate` starts new iterations on a clock; a closed model (N virtual users in a loop) waits for each answer. | When the server slows down, a closed model sends *less* load and hides the problem ("coordinated omission"). An arrival rate keeps pushing, like real customers do. |
| **Percentiles, not averages.** p50 / p95 / p99. | One slow request in a hundred is what a customer remembers; the mean hides it. |
| **Thresholds** in `options.thresholds` | The run fails (exit code) when `http_req_failed{scenario:mix}` is over 1 % or p95 over 800 ms, so the test can sit in CI later. |
| **Tagged sub-metrics** `{scenario:mix}` | The contended scenario *intentionally* produces 409s; without the tag they would count as failures of the whole run. |
| **A fresh valid card per payment** | One repeated card trips the fraud velocity rule (correctly!) and the test would measure the fraud engine, not the gateway. The script builds Luhn-valid numbers. |
| **Bulkhead as a capacity limit.** Maximum concurrent bank calls = 20, no waiting (`maxWaitDuration = 0`). | By Little's law, throughput ceiling = concurrency / latency. With a 300 ms bank that is about 20 / 0.3 = 66 bank calls per second. |

## 3. Decisions
- **Test against the real stack** (Postgres, Redis, Kafka in Docker), with the pretend bank at 300 ms: a bank that answers instantly would hide every concurrency effect.
- **No ADR**: the test changes no production code. The *finding* (the bulkhead is the first limit, and that is by design) is written in PERFORMANCE.md together with what to change to go higher.
- The server's per-key rate limit is raised for the run on the command line, not in code: production limits stay as they are.

## 4. What the run showed
See PERFORMANCE.md. In short: below the bulkhead's capacity every threshold passes (p50 333 ms, p99 373 ms at 20 payments/s, 0 refusals); above it the bulkhead refuses calls immediately ("Too many calls to the bank are already in progress"), which is exactly its job: it protects threads, memory and the database from a slow bank, and refused payments fail fast (p95 stays about 350 ms) instead of queueing forever. A second, softer limit appeared at 40/s: the outbox relay fell about 8 seconds behind (events were delayed, not lost).

One lesson about the test itself: the first version of the script counted the gateway's deliberate refusals as errors and reported a "failure" that was really the state machine working. A load test that cannot tell "designed refusal" from "bug" produces alarming numbers and no information, so the script now keeps `shed_*` and `unexpected` apart.

## 5. Interview questions
1. **What is the first bottleneck of your gateway and how do you know?** The bank-call bulkhead (20 concurrent calls) with a 300 ms bank: about 66 authorize/capture calls per second. Evidence: clean runs below the predicted ceiling (about 29 payments/s of the test's mix), and above it the server log filled with "too many calls to the bank" refusals at the rate the arithmetic predicts (24 % observed, 26 % predicted at 40/s), while latency stayed flat and the database pool showed no waiting connections.
2. **Why an arrival-rate test and not N users in a loop?** A loop waits for each response, so a slow server receives less traffic and looks better than it is. An arrival rate keeps the pressure constant.
3. **What is Little's law?** Concurrency = throughput x latency, so throughput = concurrency / latency. It predicts the ceiling of any pool, bulkhead or thread limit.
4. **Why p95/p99 and not the average?** Tail latency is what users and timeouts feel; a few slow requests barely move the mean.
5. **How do you test that a double-capture cannot happen?** Ten parallel captures of one payment: assert one 200, nine 409, zero 5xx, and that the bank saw exactly one capture (`PaymentConcurrencyTests` does this at code level, the k6 scenario does it over HTTP).
6. **Your test showed 409s as errors. Is that a failure?** No: they are the expected outcome of the race. Tag the scenario and put the threshold on the `mix` scenario only.
7. **How would you raise the limit?** Measure the real bank's latency first; raise `maxConcurrentCalls` only as far as the bank's own limits and your database pool allow; add instances; keep the bulkhead, because the alternative is unbounded queues.
8. **Why must the load test not call a real bank?** It would hit someone else's system with fake traffic, may cost money, and gives non-repeatable numbers. The pretend bank has a configurable latency for exactly this.
9. **What would you watch in production while load rises?** Capture duration histogram, bulkhead refusals, outbox lag, database pool usage (all exported in Phase 13).

## 6. Differences from the reference
The reference guide asks for a load test but gives no script. Two additions here: the `contended` scenario (correctness under load, not only speed) and the written bottleneck analysis.

## Check yourself
1. Why does a closed-model test (fixed virtual users) make a struggling server look healthier than it is?
2. Using Little's law, what is the maximum bank-call rate with a bulkhead of 20 and a 500 ms bank?
3. In the contended scenario, which database mechanism makes exactly one capture win?
4. Why are the 409 answers excluded from the failure threshold?
5. Name one change that raises the ceiling and one that would be unsafe.
