# ADR 012: Live dashboard updates with Server-Sent Events

Status: accepted (Phase 14)

## Context
The payments list should update by itself when a payment changes (a capture finishes, a webhook-driven refund lands).
The dashboard is static files and the API is stateless (no HTTP session), possibly several instances behind a load
balancer, on free hosting.

## Decision
1. **Server-Sent Events** (`GET /api/v1/live`, `text/event-stream`): a one-way stream from server to browser over plain HTTP.
2. The message only says *something changed* (`type`, `paymentId`, `status`); the page then reloads through the normal,
   authorized API calls. The stream cannot leak more than the page could already read.
3. Authentication is the usual bearer header. The browser's `EventSource` cannot send headers, so the dashboard reads the
   stream with `fetch` and parses it itself (`live.ts`), with reconnect and growing back-off.
4. In memory per instance (`LiveHub`): every instance must see every event. In Kafka mode each instance consumes in its own
   consumer group (`live-${random.uuid}`, `auto.offset.reset=latest`): a broadcast. The activity feed and webhooks use one
   shared group instead, because each event must be handled once. With the in-process transport the relay calls the handler directly.
5. Best effort: the handler swallows its own failures (a live notification must never make the outbox retry an event) and
   a missed message is harmless (the page also polls every 3 s as a fallback and reloads on reconnect).
6. A merchant holds at most 5 connections (the oldest is closed); connections last 10 minutes and are re-opened by the
   client; a 20-second keep-alive comment stops proxies closing a quiet stream.

## Alternatives
- **WebSocket / STOMP**: two-way and more featureful, but the dashboard never sends anything over it. It needs an upgrade
  handshake (more proxy trouble), its own authentication story (the handshake cannot carry headers either) and a broker or
  sticky routing for multiple instances. SSE is plain HTTP, auto-reconnecting and enough.
- **Polling only**: simplest and already there; costs a request per tab every few seconds and is never instant. Kept as the fallback.
- **Push the full payment in the message**: saves one request but duplicates authorization logic in a second place.

## Consequences
- Each open dashboard tab holds one connection (a Tomcat async request, not a thread) and some memory on one instance.
- SSE delivery is at-most-once and unordered across reconnects: the page treats events as a hint to reload, never as state.
- The security chain permits the final ASYNC dispatch of a request that was already authorized (it carries no credentials).
