#!/usr/bin/env bash
# One scripted tour of PayForge against a running dev server (./mvnw spring-boot:run).
#   sign up -> API key -> create a payment (idempotency key) -> retry the same request (replay)
#   -> capture -> refund -> show the webhook that arrived at a local echo server.
# Needs: bash, curl, python (for the tiny echo server). No jq: the JSON is read with grep/sed.
set -euo pipefail

HOST="${HOST:-http://localhost:8080}"
ECHO_PORT="${ECHO_PORT:-9999}"
RUN="$(date +%s)"
LOG="$(mktemp)"
ECHO_PID=""

say() { printf '\n\033[1m== %s\033[0m\n' "$*"; }
field() { grep -o "\"$1\":\"[^\"]*\"" | head -1 | cut -d'"' -f4; }   # first string field named $1 in JSON on stdin

cleanup() { [ -n "$ECHO_PID" ] && kill "$ECHO_PID" 2>/dev/null || true; rm -f "$LOG"; }
trap cleanup EXIT

# First interpreter that really runs (on Windows "python3" can be a Microsoft Store stub that only prints a hint).
PY=""
for candidate in python3 python py; do
  if command -v "$candidate" >/dev/null 2>&1 && "$candidate" -c 'import sys' >/dev/null 2>&1; then PY="$candidate"; break; fi
done
[ -n "$PY" ] || { echo "a working python is needed for the webhook echo server"; exit 1; }
curl -fsS "$HOST/actuator/health" >/dev/null || { echo "No server at $HOST: start it with ./mvnw spring-boot:run"; exit 1; }

say "0. A webhook receiver on :$ECHO_PORT (prints what PayForge sends)"
"$PY" - "$ECHO_PORT" "$LOG" <<'PYEOF' &
import sys, http.server
port, log = int(sys.argv[1]), sys.argv[2]
class H(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0))).decode()
        with open(log, "a") as f:
            f.write("signature: %s\nbody: %s\n\n" % (self.headers.get("PayForge-Signature", "(none)"), body))
        self.send_response(200); self.end_headers()
    def log_message(self, *a): pass
http.server.HTTPServer(("127.0.0.1", port), H).serve_forever()
PYEOF
ECHO_PID=$!

say "1. Sign up"
EMAIL="demo-$RUN@example.com"
TOKENS=$(curl -fsS -X POST "$HOST/api/v1/auth/signup" -H 'Content-Type: application/json' \
  -d "{\"email\":\"$EMAIL\",\"password\":\"correct-horse-battery\",\"businessName\":\"Demo Shop\"}")
ACCESS=$(echo "$TOKENS" | field accessToken)
echo "signed up as $EMAIL"

say "2. Create an API key (the secret is shown once)"
SECRET=$(curl -fsS -X POST "$HOST/api/v1/api-keys" -H "Authorization: Bearer $ACCESS" -H 'Content-Type: application/json' \
  -d '{"name":"demo"}' | field secret)
echo "key: ${SECRET:0:12}... (hidden)"

say "3. Register the webhook endpoint"
curl -fsS -X POST "$HOST/api/v1/webhook-endpoints" -H "Authorization: Bearer $SECRET" -H 'Content-Type: application/json' \
  -d "{\"url\":\"http://localhost:$ECHO_PORT/hook\",\"description\":\"demo echo\"}" >/dev/null && echo "registered"

BODY='{"amountPaise":49900,"currency":"INR","description":"Demo order","card":{"number":"4111111111111111","expMonth":12,"expYear":2035,"cvv":"123"}}'

say "4. Create a payment (Idempotency-Key: demo-$RUN)"
FIRST=$(curl -fsS -D - -X POST "$HOST/api/v1/payments" -H "Authorization: Bearer $SECRET" \
  -H "Idempotency-Key: demo-$RUN" -H 'Content-Type: application/json' -d "$BODY")
PAYMENT=$(echo "$FIRST" | field id)
echo "payment $PAYMENT is $(echo "$FIRST" | field status)"

say "5. Send the SAME request again: it must be a replay, not a second payment"
SECOND=$(curl -fsS -D - -X POST "$HOST/api/v1/payments" -H "Authorization: Bearer $SECRET" \
  -H "Idempotency-Key: demo-$RUN" -H 'Content-Type: application/json' -d "$BODY")
echo "same payment id: $([ "$(echo "$SECOND" | field id)" = "$PAYMENT" ] && echo yes || echo NO)"
echo "$SECOND" | grep -i '^Idempotent-Replayed' || echo "(no Idempotent-Replayed header!)"

say "6. Capture"
CAPTURED=$(curl -fsS -X POST "$HOST/api/v1/payments/$PAYMENT/capture" -H "Authorization: Bearer $SECRET" -H "Idempotency-Key: demo-$RUN-capture")
echo "status: $(echo "$CAPTURED" | field status)"

say "7. Refund 100.00 of the 499.00"
REFUND=$(curl -fsS -X POST "$HOST/api/v1/payments/$PAYMENT/refunds" -H "Authorization: Bearer $SECRET" \
  -H "Idempotency-Key: demo-$RUN-refund" -H 'Content-Type: application/json' -d '{"amountPaise":10000}')
echo "refund: $(echo "$REFUND" | field status)"
echo "payment now: $(curl -fsS "$HOST/api/v1/payments/$PAYMENT" -H "Authorization: Bearer $SECRET" | field status)"

say "8. History of the payment's states"
curl -fsS "$HOST/api/v1/payments/$PAYMENT/history" -H "Authorization: Bearer $SECRET"; echo

say "9. Webhooks received (events travel outbox -> Kafka -> dispatcher, so give them a few seconds)"
for _ in $(seq 1 20); do
  [ "$(grep -c '^signature' "$LOG" || true)" -ge 3 ] && break
  sleep 1
done
cat "$LOG" | head -n 30
echo "received $(grep -c '^signature' "$LOG" || true) webhook(s); each carries a signature header to verify (docs/webhooks.md)"
say "Done"
