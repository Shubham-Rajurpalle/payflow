# Phase 15: API docs and the demo

A gateway is only as good as the first ten minutes a developer spends with it. This phase adds three ways to meet the API without reading the code: a generated reference, a file of ready-made requests, and a one-command story.

## 1. What was built and how it flows
| Piece | What it is | How to use it |
|---|---|---|
| Swagger UI | The reference springdoc generates from the controllers and DTOs (switched off in the `prod` profile). | Run the app, open `http://localhost:8080/swagger-ui`. |
| `docs/api.http` | Every endpoint as a request that VS Code (REST Client) and IntelliJ run directly. Variables hold the token and ids. | Open the file, click "Send request" above a call. |
| `scripts/demo.sh` | The whole life of a payment, steps 0 to 9, against a running dev server. | `./scripts/demo.sh` |

The demo story: start a webhook receiver -> sign up -> create an API key -> register the webhook endpoint -> create a payment with an `Idempotency-Key` -> send the **same request again** (same payment id, header `Idempotent-Replayed: true`, no second charge) -> capture -> refund part -> show the payment's history -> show the **webhooks** the receiver got, each with its signature header.

```
demo.sh --curl--> PayForge API --> outbox --> Kafka --> webhook dispatcher --POST (signed)--> echo receiver on :9999
                                                                                                 |
                  demo.sh prints each received body and its PayForge-Signature header <---------+
```

## 2. Things used for the first time
| Name | What / why |
|---|---|
| OpenAPI | A machine-readable description of the API (paths, schemas, errors). Swagger UI and client generators read it. |
| springdoc `springdoc-openapi-starter-webmvc-ui` 3.x | Builds the OpenAPI document by reading Spring MVC mappings at runtime. 3.x is the line for Boot 4 / Jackson 3; 2.x fails on Jackson 3. |
| `.http` file | Plain-text requests with `{{variables}}`; lives in git, so the examples cannot rot unnoticed in a wiki. |
| `curl -sS -D -` | `-D -` prints the response headers, which is how the script shows `Idempotent-Replayed` and the signature. |
| Local echo server | A tiny HTTP server the script starts, so "the webhook arrives" is shown, not claimed. The script picks the first interpreter that really runs (on Windows `python3` can be a Store stub that does nothing). |

## 3. Decisions
- **Swagger is switched off in production** (`springdoc.api-docs.enabled=false` in `application-prod.yaml`). A public map of every endpoint helps attackers more than customers; the docs live in the repo and the portfolio demo instead.
- **The demo is a shell script, not a test.** Tests prove behaviour; the script *tells* the behaviour in the order an interviewer cares about. It prints each step's result and the interesting headers. (Reusing a key with a different body is covered by the idempotency tests, not by the script: it returns 422.)
- No new ADR: nothing here is expensive to reverse.

## 4. Verification
`./scripts/demo.sh` was run against the dev server: every step passes, the replay returns the same payment id with `Idempotent-Replayed: true`, and the receiver logs the signed webhooks for the payment's events.

## 5. Interview questions
1. **Why a `.http` file when there is Swagger UI?** It is versioned with the code, runs offline, shows a *sequence* (login, then use the token), and doubles as a regression checklist. Swagger shows single calls.
2. **Why is Swagger disabled in prod?** Less attack surface and information leakage; the reference is for developers, who can run it locally.
3. **How does the demo prove idempotency?** It sends the same `Idempotency-Key` twice: the second answer carries the same payment id and the replay header, so no second payment was created.
4. **What happens with the same key and another body?** The key is bound to a hash of the request; reuse with a different body is a client bug and is refused with 422 rather than silently accepted.
5. **How do you verify a webhook?** Recompute `HMAC-SHA256(secret, t + "." + body)`, compare in constant time, and reject if `t` is older than the tolerance window (replay protection).
6. **Why does the echo server matter for the demo?** It is the receiver, so the audience sees the outbox -> dispatcher -> HTTP path work end to end, not just a status field.
7. **Where does OpenAPI come from here, annotations or a file?** Generated from the controllers and record DTOs at runtime; there is no hand-written spec to drift.
8. **How would you version the API?** Path prefix (`/api/v1`, used here). Additive changes stay in v1; breaking ones get v2 and both run for a deprecation period.

## 6. Differences from the reference
The reference guide stops at Swagger. The `.http` file and the story-telling script are additions, because "can I run it in two minutes?" decides whether a reviewer tries it at all.

## Check yourself
1. What exactly makes the second request in the demo a *replay* and not a second payment?
2. Why does the script need a local server to show webhooks?
3. What would go wrong if Swagger UI stayed on in production with no login?
4. In `.http`, why store the access token in a variable instead of pasting it into each request?
5. If a request that reuses a key with a different body returned 200, which part of the idempotency design would be broken?
