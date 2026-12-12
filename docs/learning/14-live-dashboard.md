# Phase 14: the dashboard goes live

The dashboard itself (login, payments with cursor pagination and a status filter, payment history, API keys, webhook endpoints, fraud rules, 3-D Secure, settlement, disputes, audit log, metrics) was built phase by phase, one screen per phase. This phase adds what was missing: **live updates**.

## 1. What was built and how it flows
```
payment changes -> outbox event -> (Kafka topic | in-process call) -> LiveEventHandler
   -> LiveHub.publish(merchantId, {"type","paymentId","status"})   -> every open stream of THAT merchant
browser: watchLive() (fetch + ReadableStream)  -> reloads the list once (300 ms debounce); the page shows "live"/"offline"
```
Try it: log in, open Payments in two tabs, create a payment in one; the other updates without a click.

## 2. Classes and annotations used for the first time
| Name | What / why |
|---|---|
| `SseEmitter` | Spring MVC's handle for one open SSE response: `send()` writes an event, `complete()` ends it. The request thread is released (async); the connection stays. |
| `produces = TEXT_EVENT_STREAM_VALUE` | The response is an event stream (`event:` / `data:` lines, blank line between messages). |
| `@KafkaListener(groupId = "live-${random.uuid}", properties = "auto.offset.reset=latest")` | A group of its own per instance, reading only new events: broadcast, not work sharing. |
| `${random.uuid}` | Spring Boot's random property source; a fresh value on each start. |
| `dispatcherTypeMatchers(ASYNC).permitAll()` | The end of an async request is dispatched again without credentials; the original request was already authorized. |
| `TextDecoderStream` / `ReadableStream` (browser) | Reads the response body as it arrives. `EventSource` would be simpler but cannot send the `Authorization` header. |
| `ConcurrentHashMap` + `CopyOnWriteArrayList` | The hub is read by many event threads and changed by connects/disconnects; copy-on-write lists suit "many reads, few writes". |

## 3. Decisions
See [ADR 012](../adr/012-live-updates-sse.md): SSE over WebSocket/STOMP, hint-only messages, broadcast consumer groups, best-effort delivery with polling as the fallback.

## 4. Tests (8 new)
- The stream needs a login (401).
- A payment's events reach the owner's open stream and not another merchant's; the message holds no card data, amount or e-mail.
- Malformed events never throw (they would block the outbox).
- At most 5 connections per merchant; the heartbeat is an SSE comment.
- Through real Kafka: an event reaches the stream (retried until the new consumer group has its partitions).
- With the in-process transport there is no Kafka live listener.

## 5. Interview questions
1. **SSE or WebSocket, and why?** One-way server-to-client updates over plain HTTP, automatic reconnect, no special proxy support: SSE. WebSocket when the client also sends frequently (chat, games).
2. **How do you push to a user connected to a different instance?** Every instance receives every event (broadcast through a per-instance Kafka group, Redis pub/sub, or sticky routing) and each tells only its own connections.
3. **Why do the activity feed and the live stream use different consumer groups?** Same group = each event goes to ONE consumer (work sharing). Different group per instance = every instance gets every event (broadcast).
4. **Why send only a hint and not the payment?** Authorization stays in one place (the API); a stream bug cannot leak data; the page stays correct even if messages are lost.
5. **What happens when the connection drops?** The client reconnects with back-off and reloads; polling covers the gap. Delivery is at-most-once.
6. **Why can't `EventSource` be used here?** It cannot set request headers, so no bearer token. The alternatives (token in the URL, cookies) leak tokens into logs or open CSRF.
7. **How do you stop one user exhausting the server?** A cap per merchant (5), a timeout (10 min), a rate limiter in front, and no thread held per connection.
8. **Why a keep-alive comment?** Proxies and load balancers close idle connections; a comment line is ignored by the page but resets their timers and exposes dead peers.
9. **Why swallow exceptions in the live handler?** In the in-process transport a thrown exception makes the relay retry the event for every consumer, delaying webhooks and the activity feed because a browser went away.
10. **What is "ASYNC dispatch" and why did security need a rule for it?** After an async request completes the container dispatches it again; that pass has no credentials, and the stateless filter chain would deny it.

## 6. Differences from the reference
SSE instead of STOMP (ADR 012), with the polling fallback kept. The "payment detail" is the expandable history row on the Payments page rather than a separate route.

## Check yourself
1. Two instances run behind a load balancer; a merchant's tab is connected to instance A and the capture happens on instance B. Which components make the tab update?
2. Why does `LiveKafkaListener` use `auto.offset.reset=latest` while a normal consumer group usually reads from the earliest offset?
3. What would break if `LiveEventHandler` threw on a malformed event under the in-process transport?
4. The stream shows "offline" but payments still refresh. Which mechanism is doing that?
5. Why is it safe that a message only contains the payment id and status?
