#!/usr/bin/env bash
# Smoke test: the whole money flow against a RUNNING PayForge, with assertions. Exits non-zero on any failure, so it
# can gate a deploy or run on a schedule (.github/workflows/smoke.yml).
#
#   scripts/smoke.sh https://payforge.example.com
#   SMOKE_WEBHOOK_URL=https://webhook.site/<your-id> scripts/smoke.sh https://payforge.example.com
#
# It only ever uses TEST cards against the pretend bank and creates one throw-away merchant per run.
# Needs: bash, curl. No jq: JSON is read with grep/sed.
# Optional SMOKE_WEBHOOK_URL: a public https receiver. A deployed server cannot reach localhost, and PayForge refuses
# private addresses (that refusal is itself checked below), so a real delivery can only be proven with a public URL.
set -uo pipefail

BASE="${1:-${BASE_URL:-}}"
[ -n "$BASE" ] || { echo "usage: $0 <base-url>   (e.g. http://localhost:8080)"; exit 2; }
BASE="${BASE%/}"
RUN="$(date +%s)-$RANDOM"
BODY_FILE="$(mktemp)"
HDR_FILE="$(mktemp)"
trap 'rm -f "$BODY_FILE" "$HDR_FILE"' EXIT

PASSED=0
FAILED=0
CODE=""

field() { grep -o "\"$1\":\"[^\"]*\"" | head -1 | cut -d'"' -f4; }   # first string field named $1 in JSON on stdin
body() { cat "$BODY_FILE"; }

# call METHOD PATH [curl args...]: stores body and headers, sets CODE to the HTTP status (000 = no answer).
call() {
  local method="$1" path="$2"; shift 2
  CODE=$(curl -sS -m 30 -o "$BODY_FILE" -D "$HDR_FILE" -w '%{http_code}' -X "$method" "$BASE$path" "$@" 2>/dev/null) || CODE="000"
}

ok() { PASSED=$((PASSED + 1)); printf '  \033[32mPASS\033[0m  %s\n' "$1"; }
bad() { FAILED=$((FAILED + 1)); printf '  \033[31mFAIL\033[0m  %s  (HTTP %s: %s)\n' "$1" "$CODE" "$(body | head -c 200)"; }
expect_code() { if [ "$CODE" = "$1" ]; then ok "$2"; else bad "$2 (wanted $1)"; fi; }
expect_eq() { if [ "$1" = "$2" ]; then ok "$3"; else bad "$3 (wanted '$2', got '$1')"; fi; }

JSON=(-H 'Content-Type: application/json')
GOOD_CARD='{"number":"4111111111111111","expMonth":12,"expYear":2035,"cvv":"123"}'

echo "Smoke test against $BASE (run $RUN)"

echo "1. The service is up"
call GET /actuator/health
expect_code 200 "health endpoint answers"
expect_eq "$(body | field status)" "UP" "health status is UP"

echo "2. Security basics"
call GET /api/v1/payments
expect_code 401 "no credentials -> 401"
call POST /api/v1/payments "${JSON[@]}" -H 'Authorization: Bearer not-a-real-key' -d '{}'
expect_code 401 "a made-up API key -> 401"

echo "3. Sign up, then create an API key"
call POST /api/v1/auth/signup "${JSON[@]}" \
  -d "{\"email\":\"smoke-$RUN@example.com\",\"password\":\"correct-horse-battery\",\"businessName\":\"Smoke $RUN\"}"
expect_code 201 "sign-up"
ACCESS="$(body | field accessToken)"
[ -n "$ACCESS" ] && ok "an access token came back" || bad "an access token came back"
call POST /api/v1/api-keys "${JSON[@]}" -H "Authorization: Bearer $ACCESS" -d '{"name":"smoke"}'
expect_code 201 "API key created"
SECRET="$(body | field secret)"
[ -n "$SECRET" ] && ok "the secret is shown once" || bad "the secret is shown once"
AUTH=(-H "Authorization: Bearer $SECRET")
if [ -z "$SECRET" ]; then echo "cannot continue without an API key"; exit 1; fi

echo "4. Create a payment with an idempotency key, then retry it"
PAY_BODY="{\"amountPaise\":49900,\"currency\":\"INR\",\"description\":\"smoke\",\"card\":$GOOD_CARD}"
call POST /api/v1/payments "${JSON[@]}" "${AUTH[@]}" -H "Idempotency-Key: smoke-$RUN" -d "$PAY_BODY"
expect_code 201 "payment created"
PAYMENT="$(body | field id)"
expect_eq "$(body | field status)" "AUTHORIZED" "a test card is authorized"
call POST /api/v1/payments "${JSON[@]}" "${AUTH[@]}" -H "Idempotency-Key: smoke-$RUN" -d "$PAY_BODY"
expect_eq "$(body | field id)" "$PAYMENT" "the retry returns the SAME payment (no second charge)"
grep -qi '^Idempotent-Replayed: true' "$HDR_FILE" && ok "the retry is marked as a replay" || bad "the retry is marked as a replay"
call POST /api/v1/payments "${JSON[@]}" "${AUTH[@]}" -H "Idempotency-Key: smoke-$RUN" \
  -d "{\"amountPaise\":99900,\"currency\":\"INR\",\"description\":\"smoke\",\"card\":$GOOD_CARD}"
expect_code 422 "the same key with a different body is refused"

echo "5. Capture and refund"
call POST "/api/v1/payments/$PAYMENT/capture" "${AUTH[@]}" -H "Idempotency-Key: smoke-$RUN-capture"
expect_code 200 "capture"
expect_eq "$(body | field status)" "CAPTURED" "status is CAPTURED"
call POST "/api/v1/payments/$PAYMENT/refunds" "${JSON[@]}" "${AUTH[@]}" -H "Idempotency-Key: smoke-$RUN-refund" -d '{"amountPaise":10000}'
expect_code 201 "partial refund"
call GET "/api/v1/payments/$PAYMENT" "${AUTH[@]}"
expect_eq "$(body | field status)" "PARTIALLY_REFUNDED" "status is PARTIALLY_REFUNDED"
call GET "/api/v1/payments/$PAYMENT/history" "${AUTH[@]}"
expect_code 200 "history is readable"

echo "6. A bad request is refused with a clear error"
call POST /api/v1/payments "${JSON[@]}" "${AUTH[@]}" -H "Idempotency-Key: smoke-$RUN-bad" \
  -d "{\"amountPaise\":-5,\"currency\":\"INR\",\"card\":$GOOD_CARD}"
case "$CODE" in 400|422) ok "a negative amount is rejected ($CODE)";; *) bad "a negative amount is rejected";; esac

echo "7. Webhooks"
call POST /api/v1/webhook-endpoints "${JSON[@]}" "${AUTH[@]}" -d '{"url":"http://169.254.169.254/latest/meta-data/"}'
case "$CODE" in 400|422) ok "a cloud-metadata address is refused as a webhook target (SSRF guard)";; *) bad "a cloud-metadata address is refused as a webhook target (SSRF guard)";; esac
if [ -n "${SMOKE_WEBHOOK_URL:-}" ]; then
  call POST /api/v1/webhook-endpoints "${JSON[@]}" "${AUTH[@]}" -d "{\"url\":\"$SMOKE_WEBHOOK_URL\"}"
  expect_code 201 "endpoint registered at the receiver"
  ENDPOINT="$(body | field id)"
  call POST "/api/v1/webhook-endpoints/$ENDPOINT/test" "${AUTH[@]}"
  DELIVERED=""
  for _ in $(seq 1 30); do
    call GET /api/v1/webhook-deliveries "${AUTH[@]}"
    if body | grep -q '"status":"DELIVERED"'; then DELIVERED=yes; break; fi
    sleep 2
  done
  [ -n "$DELIVERED" ] && ok "a signed test event was DELIVERED to the receiver" || bad "a signed test event was DELIVERED to the receiver"
  call DELETE "/api/v1/webhook-endpoints/$ENDPOINT" "${AUTH[@]}"
else
  echo "  (skipped: set SMOKE_WEBHOOK_URL to a public https receiver to prove a real delivery)"
fi

echo
if [ "$FAILED" -eq 0 ]; then
  printf '\033[32mSMOKE TEST PASSED\033[0m  (%s checks)\n' "$PASSED"
  exit 0
fi
printf '\033[31mSMOKE TEST FAILED\033[0m  (%s passed, %s failed)\n' "$PASSED" "$FAILED"
exit 1
