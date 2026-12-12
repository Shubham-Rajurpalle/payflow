# Receiving PayForge webhooks

PayForge sends `POST` requests with a JSON body to every endpoint you register (`POST /api/v1/webhook-endpoints`). The secret (`whsec_...`) is returned **once**, at registration.

## Request

```
POST /your/path
Content-Type: application/json
PayForge-Event-Id:   2f1c...        (same on every retry; use it to de-duplicate)
PayForge-Event-Type: payment.captured
PayForge-Signature:  t=1700000000,v1=5257a869e7ecebeda32affa62cdca3fa51cad7e77a0e56ff536d0ce8e108d8bd

{"id":"2f1c...","type":"payment.captured","createdAt":"...","data":{"payment":{...},"refund":null}}
```

Event types: `payment.authorized`, `payment.failed`, `payment.captured`, `payment.voided`, `refund.succeeded`, `refund.failed` (and `webhook.test` from the "Send test" button).

## Verify (always)

`v1 = hex( HMAC-SHA256( secret, t + "." + rawBody ) )`. Use the **raw** request body (before any JSON parsing), compare in **constant time**, and reject if `t` is more than 5 minutes from your clock. The timestamp is signed, so an old request cannot be replayed with a fresh `t`.

### Java

```java
static boolean verify(String secret, String header, String rawBody) throws Exception {
    long t = 0; List<String> sigs = new ArrayList<>();
    for (String part : header.split(",")) {
        String[] kv = part.trim().split("=", 2);
        if (kv[0].equals("t")) t = Long.parseLong(kv[1]);
        if (kv[0].equals("v1")) sigs.add(kv[1]);
    }
    if (Math.abs(Instant.now().getEpochSecond() - t) > 300) return false;
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(secret.getBytes(UTF_8), "HmacSHA256"));
    byte[] expected = HexFormat.of().formatHex(mac.doFinal((t + "." + rawBody).getBytes(UTF_8))).getBytes(UTF_8);
    boolean ok = false;
    for (String s : sigs) ok |= MessageDigest.isEqual(expected, s.getBytes(UTF_8));
    return ok;
}
```

### Node.js (Express: use `express.raw({type: 'application/json'})` so you get the raw body)

```js
const crypto = require('crypto')
function verify(secret, header, rawBody) {
  const parts = Object.fromEntries(header.split(',').map(p => p.split('=')))
  if (Math.abs(Date.now() / 1000 - Number(parts.t)) > 300) return false
  const expected = crypto.createHmac('sha256', secret).update(`${parts.t}.${rawBody}`).digest('hex')
  const a = Buffer.from(expected), b = Buffer.from(parts.v1 || '')
  return a.length === b.length && crypto.timingSafeEqual(a, b)
}
```

## Answer and retries

Answer **2xx** within 5 seconds. Anything else (including a redirect, a timeout or a connection error) is a failure and is retried after about 1 min, 5 min, 30 min, 2 h and 6 h (each +-10 %). After that the delivery is `FAILED`; replay it with `POST /api/v1/webhook-deliveries/{id}/replay` or the Replay button.

Delivery is **at least once** and **not ordered**: de-duplicate on `PayForge-Event-Id` and use `createdAt` / the payment's current state, not arrival order.

## Where we will and will not send

https on the public internet only. Private, loopback, link-local (including the cloud metadata address), CGNAT and reserved addresses are refused at registration and again on every send. Redirects are not followed.
