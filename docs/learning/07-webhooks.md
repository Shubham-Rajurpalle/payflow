# Phase 7: webhooks

## 1. What was built

```
Kafka event ──> WebhookConsumer (group webhook-dispatcher)           own transaction
                  for each active endpoint subscribed to the type:
                    INSERT webhook_deliveries (PENDING, body = the exact JSON to send)   ON CONFLICT (endpoint, event) DO NOTHING
WebhookDispatcher (every 1 s)
  1. lease:  UPDATE ... SET next_attempt_at = now + 2 min ... FOR UPDATE SKIP LOCKED RETURNING   (short tx)
  2. send:   HTTPS POST, 5 s timeout, no redirects, signed          (NO transaction)
  3. result: DELIVERED | retry with backoff | FAILED               (short tx)
```

API: `POST/GET/DELETE /api/v1/webhook-endpoints`, `POST .../{id}/test`, `GET /api/v1/webhook-deliveries?status=`, `POST .../{id}/replay`. Dashboard "Webhooks" screen. Receiver guide with verification snippets: [docs/webhooks.md](../webhooks.md).

### Why consume and send are two steps
The consumer only writes rows; it never calls the merchant. A merchant server that takes 5 s per request would otherwise stall Kafka consumption for everybody. The delivery table also *is* the retry queue and the audit trail the merchant sees.

### Why a lease instead of a long transaction
CLAUDE.md: no HTTP call inside a DB transaction. Claiming by moving `next_attempt_at` into the future commits immediately; the HTTP call then runs with no transaction and no lock. If the process dies mid-send, the lease expires and the delivery is retried: at-least-once, which is why receivers get an `PayForge-Event-Id` to de-duplicate on.

### Signature (known issue 7)
`PayForge-Signature: t=<unix>,v1=<hex HMAC-SHA256(secret, t + "." + body)>`. The timestamp is **inside** the signed text, so a captured request cannot be replayed later with a fresh timestamp; the receiver rejects `|now - t| > 5 min`. Comparison uses `MessageDigest.isEqual` (constant time). Several `v1=` values are accepted for secret rotation. Each retry sends the same body bytes with a new `t`.

### SSRF guard (known issue 7), see `UrlGuard`
A merchant chooses the URL; our server makes the request. Rules: https only (http/loopback only in dev/test via config), no `user:pass@`, **resolve the host and check every address** (loopback, any-local, link-local = metadata `169.254.169.254`, private 10/8 172.16/12 192.168/16, fc00::/7, CGNAT 100.64/10, multicast, reserved, IPv4-mapped/NAT64 IPv6 forms), same check again **before every send**, no redirects. Error text is the same for every blocked kind (no probing of the internal network). Known limit: the HTTP client does its own DNS lookup, so a hostile DNS server could answer differently in the few milliseconds between our check and its lookup; the airtight fix is connecting to the checked IP directly (custom socket factory), noted as future work.

### Secrets
`whsec_` + 32 random bytes, shown once. Stored **encrypted** with AES-256-GCM (`SecretCipher`, key from `WEBHOOK_SECRET_KEY`): unlike API keys we need the secret itself to sign, so hashing is impossible; encryption keeps a DB dump from leaking all secrets.

## 2. Annotations and classes used for the first time

| Name | What / why |
|---|---|
| `java.net.http.HttpClient` with `Redirect.NEVER`, `HttpRequest.timeout` | Built-in client; redirects off; per-request timeout. |
| `Executors.newVirtualThreadPerTaskExecutor()` + `Semaphore(10)` | Cheap threads for blocking I/O; the semaphore bounds real parallelism (CLAUDE.md issue 13: cap pools). |
| `UPDATE ... FROM ... WHERE id IN (SELECT ... FOR UPDATE SKIP LOCKED) RETURNING` | Claim-and-read in one statement. |
| `Cipher "AES/GCM/NoPadding"`, `GCMParameterSpec` | Authenticated encryption; fresh 12-byte IV per message. |
| `InetAddress.getAllByName`, `isSiteLocalAddress` ... | Address classification for the SSRF guard (plus manual byte checks Java lacks: CGNAT, ULA, mapped IPv6). |
| `com.sun.net.httpserver.HttpServer` (tests) | A real local receiver without extra libraries. |
| `@ParameterizedTest` + `@ValueSource` | One test body over many hostile URLs. |

## 3. Decisions
- Webhook secrets encrypted, not hashed (see above). One secret per endpoint.
- Deliveries store the exact body, so retries and replays are byte-identical.
- Unordered delivery documented; ordering per endpoint would need a head-of-line queue and one stuck merchant would block all their events.
- 20 endpoints per merchant; deactivating an endpoint cancels its pending deliveries.
- Retry delays are configuration (`retry-delays`), 1 min ... 6 h by default; tests use 1 h and 2 h.

## 4. Tests (WebhookSignatureTests 11, UrlGuardTests 41, SecretCipherTests 5, WebhookFlowTests 15)
Signature: format, determinism, timestamp changes the MAC, tampered body / wrong secret / old / future / forged timestamp rejected, rotation, malformed headers. SSRF: 20+ hostile URLs (metadata, loopback, private, CGNAT, ULA, mapped IPv6, number forms), schemes, credentials, public addresses accepted, dev flags never open private ranges. Flow (real Kafka + real HTTP receiver): payment -> signed delivery verified like a merchant would; secret shown once and stored encrypted; subscription filter; duplicate Kafka message -> one delivery; test button; **500 -> backoff (1 h +-10 %) -> 3rd failure FAILED -> no more sends -> replay -> DELIVERED, same body every attempt**; timeout; **redirect not followed**; **4 parallel dispatchers, 45 deliveries, each sent exactly once**; internal URL rejected at registration; URL that became internal after registration blocked at send time; other merchant gets 404 on everything; delete cancels pending; bad event type and endpoint limit.

## 5. Interview questions
1. **Why sign webhooks, and what does the timestamp add?** Authenticity and integrity; the timestamp limits replay of a captured request.
2. **Why compare signatures in constant time?** A normal `equals` returns early at the first differing byte; timing reveals how many leading bytes were right.
3. **Why do you need the raw body to verify?** Re-serialising parsed JSON changes whitespace/ordering, so the MAC no longer matches.
4. **What is SSRF and how do you prevent it for webhooks?** The server makes requests to attacker-chosen URLs; validate scheme, resolve and check all IPs, re-check at send, no redirects, bounded timeout, same error for all blocks.
5. **Why re-check at send time?** DNS can change after registration (rebinding).
6. **Why not call the merchant inside the Kafka consumer?** A slow receiver blocks consumption; decouple with a delivery table.
7. **What delivery guarantee do webhooks give and what must receivers do?** At least once; de-duplicate on event id; don't rely on order.
8. **Why retry with backoff and jitter?** Don't hammer a failing server; jitter avoids synchronized retry storms.
9. **How do two dispatcher instances avoid double-sending?** Lease with `FOR UPDATE SKIP LOCKED` in a short transaction.
10. **Why encrypt the secret rather than hash it?** We must use the secret to sign; encryption at rest protects against DB leaks.

## 6. Differences from the reference
Timestamped signature + tolerance + constant-time compare; SSRF guard incl. DNS resolution and send-time re-check; no redirects; encrypted secrets; lease-based dispatch with no transaction around HTTP; manual replay; test event; per-merchant isolation of every endpoint.

## Check yourself
1. Walk through what happens when a merchant's server returns 503 three times and then 200.
2. Why does the replayed delivery have a different `t` but the same body?
3. Name three ways `https://evil.example.com` could still reach an internal IP and which of them the guard covers.
4. What does the lease protect, and what happens if the process dies after the HTTP call but before marking the result?
5. Why is `webhook.test` not in the list of subscribable events?
