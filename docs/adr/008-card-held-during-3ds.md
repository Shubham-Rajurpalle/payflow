# ADR 008: Holding the card, encrypted, while a 3-D Secure challenge is open

Status: accepted (Phase 10)

## Context
When the fraud check asks for 3-D Secure, the payment cannot go to the bank until the cardholder has proved who they
are. That happens in a LATER request, often minutes later and from the customer's browser, which has no merchant
credentials and never sees the card. To authorize afterwards we need the card number again, but until now it only
lived in the memory of the one request that carried it ("only brand and last4 are stored").

## Decision
Keep the card inside the challenge row (`three_ds_sessions.card_cipher`) **encrypted with AES-256-GCM**, with its own
key (`THREEDS_CARD_KEY`, not shared with the webhook key), and **set it to NULL the moment the challenge ends in any
way**: success (after the payment was resumed), too many wrong codes, expiry. The challenge lives 10 minutes at most
(`payforge.threeds.ttl`). The card is never logged (`CardDetails.toString()` masks it) and the API never returns it.

## Alternatives
- **A card vault / tokenization service**: how real gateways do it. The right answer in production (and the only one
  that keeps this system out of the strictest card-data audit scope), but it is a separate, certified system; out of
  scope for a learning project whose cards are all pretend.
- **Ask the merchant to send the card again after the challenge**: the customer's browser never had it, and it would
  push card handling to the merchant's server.
- **Store nothing and fail the payment**: then 3-D Secure could never complete a payment.
- **Keep the card in application memory**: lost on restart and wrong with two instances behind a load balancer.

## Consequences
- A database dump taken while challenges are open exposes nothing without the key; after they end it holds no card.
- The window of exposure is bounded by the ttl and by the clean-up in every ending (and the reconcile job, which also
  removes cards of challenges that ended while the server was down).
- CVV: a real system must never store it (PCI DSS forbids keeping it after authorization; before authorization is a
  grey area). The pretend bank here never checks it, but it is carried so the flow is realistic. In production, use a vault.
- If `THREEDS_CARD_KEY` is rotated while challenges are open, those challenges fail to decrypt; with a 10 minute life
  that is an accepted, visible failure (the customer retries the payment).
