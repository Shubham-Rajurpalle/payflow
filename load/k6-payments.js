// PayForge load test (k6). Two scenarios against one merchant's API key:
//   mix        create + capture a payment, at a steady arrival rate (RATE iterations per second, 2 requests each)
//   contended  create one payment, then capture it from 10 clients AT ONCE: never more than one may win, every
//              answer must be 200, 409 or an honest 503. This is the "same payment" race the row lock exists for.
//
// Past the bank bulkhead's capacity the gateway SHEDS load on purpose (see docs/PERFORMANCE.md): a payment whose
// authorization was refused is created FAILED, and a refused capture answers 503 "nothing was changed". Those are
// counted as shed_*, not as errors. An error is anything else: that is the 'unexpected' counter, and it must stay 0.
//
//   k6 run -e HOST=http://localhost:8080 -e RATE=40 -e DURATION=60s load/k6-payments.js
//   (in Docker: docker run --rm -i -e HOST=http://host.docker.internal:8080 grafana/k6 run - < load/k6-payments.js)
//
// The server must be started with the per-key rate limit raised, otherwise the limiter (correctly) answers 429:
//   --payforge.ratelimit.plans.STARTER.capacity=1000000 --payforge.ratelimit.plans.STARTER.refill-per-second=1000000
import http from 'k6/http';
import { check } from 'k6';
import { Counter, Trend } from 'k6/metrics';

// No remote import: the test must run offline.
function uuidv4() {
  return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, (c) => {
    const r = (Math.random() * 16) | 0;
    return (c === 'x' ? r : (r & 0x3) | 0x8).toString(16);
  });
}

const HOST = __ENV.HOST || 'http://localhost:8080';
const RATE = parseInt(__ENV.RATE || '40');
const DURATION = __ENV.DURATION || '60s';

const captureOk = new Counter('capture_winners');
const capture409 = new Counter('capture_conflicts');
const captureLatency = new Trend('capture_latency', true);
// What the mix scenario's captures answered when it was not a clean 200 (the summary shows one counter per code).
const shedAtAuthorize = new Counter('shed_at_authorize'); // created, but the bank bulkhead refused: payment is FAILED
const shedAtCapture = new Counter('shed_at_capture'); // 503: the bank bulkhead refused the capture, state unchanged
const unexpected = new Counter('unexpected'); // anything that is neither success nor a designed refusal
let sampled = 0;

export const options = {
  scenarios: {
    mix: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: 50,
      maxVUs: 400,
      exec: 'mix',
    },
    contended: {
      executor: 'constant-arrival-rate',
      rate: Math.max(1, Math.floor(RATE / 8)),
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: 30,
      maxVUs: 200,
      exec: 'contended',
    },
  },
  thresholds: {
    'http_req_failed{scenario:mix}': ['rate<0.01'],
    'http_req_duration{scenario:mix}': ['p(95)<800'],
    'checks{scenario:contended}': ['rate==1'],
    unexpected: ['count==0'],
  },
};

const json = { 'Content-Type': 'application/json' };

// A fresh, valid (Luhn) card per payment. One card used over and over is exactly what the fraud engine's velocity
// rule exists to stop (it would answer REQUIRES_ACTION or FAILED), which would measure the fraud rule, not the gateway.
function luhnCard() {
  const digits = [4];
  for (let i = 0; i < 14; i++) digits.push(Math.floor(Math.random() * 10));
  let sum = 0;
  for (let i = 0; i < digits.length; i++) {
    let d = digits[digits.length - 1 - i];
    if (i % 2 === 0) { d *= 2; if (d > 9) d -= 9; }
    sum += d;
  }
  digits.push((10 - (sum % 10)) % 10);
  return digits.join('');
}
const newCard = () => ({ number: luhnCard(), expMonth: 12, expYear: 2035, cvv: '123' });

export function setup() {
  const email = `load-${Date.now()}@example.com`;
  const signup = http.post(`${HOST}/api/v1/auth/signup`, JSON.stringify({ email, password: 'correct-horse-battery', businessName: 'Load test' }), { headers: json });
  const token = signup.json('accessToken');
  const key = http.post(`${HOST}/api/v1/api-keys`, JSON.stringify({ name: 'k6' }), { headers: { ...json, Authorization: `Bearer ${token}` } });
  return { secret: key.json('secret') };
}

function create(data, amountPaise) {
  return http.post(
    `${HOST}/api/v1/payments`,
    JSON.stringify({ amountPaise, currency: 'INR', description: 'k6', card: newCard() }),
    { headers: { ...json, Authorization: `Bearer ${data.secret}`, 'Idempotency-Key': uuidv4() }, tags: { name: 'create' } },
  );
}

export function mix(data) {
  const created = create(data, 10000 + Math.floor(Math.random() * 90000));
  if (!check(created, { 'created 201': (r) => r.status === 201 })) {
    unexpected.add(1);
    // status 0 = the client itself failed (timeout, reset), anything else is what the server said
    if (sampled++ < 3) console.error(`create answered ${created.status} (${created.error || 'no client error'}): ${String(created.body).slice(0, 200)}`);
    return;
  }
  if (created.json('status') !== 'AUTHORIZED') {
    shedAtAuthorize.add(1); // designed: bank bulkhead full -> payment FAILED, nothing to capture
    return;
  }
  const res = http.post(`${HOST}/api/v1/payments/${created.json('id')}/capture`, null, {
    headers: { Authorization: `Bearer ${data.secret}`, 'Idempotency-Key': uuidv4() },
    tags: { name: 'capture' },
  });
  captureLatency.add(res.timings.duration);
  if (res.status === 503) {
    shedAtCapture.add(1);
    return;
  }
  const ok = check(res, { 'captured 200': (r) => r.status === 200 && r.json('status') === 'CAPTURED' });
  if (!ok) {
    unexpected.add(1);
    if (sampled++ < 3) console.error(`capture answered ${res.status}: ${String(res.body).slice(0, 200)}`);
  }
}

export function contended(data) {
  const created = create(data, 25000);
  if (created.status !== 201) {
    unexpected.add(1);
    return;
  }
  if (created.json('status') !== 'AUTHORIZED') {
    shedAtAuthorize.add(1); // nothing to race for
    return;
  }
  const id = created.json('id');
  const requests = [];
  for (let i = 0; i < 10; i++) {
    requests.push(['POST', `${HOST}/api/v1/payments/${id}/capture`, null,
      { headers: { Authorization: `Bearer ${data.secret}`, 'Idempotency-Key': uuidv4() }, tags: { name: 'capture_race' } }]);
  }
  const responses = http.batch(requests);
  const winners = responses.filter((r) => r.status === 200).length;
  const conflicts = responses.filter((r) => r.status === 409).length;
  const refused = responses.filter((r) => r.status === 503).length;
  captureOk.add(winners);
  capture409.add(conflicts);
  shedAtCapture.add(refused);
  // Invariants, not exact counts: a refusal (503) leaves the payment AUTHORIZED, so a later request in the batch
  // may still win, or none may. What may NEVER happen is two winners or an answer outside 200/409/503.
  const holds = check(null, {
    'never more than one capture wins': () => winners <= 1,
    'only 200, 409 or an honest 503': () => winners + conflicts + refused === 10,
    'exactly one winner unless the bank refused': () => winners === 1 || refused > 0,
  });
  if (!holds) unexpected.add(1);
}
