# ADR 011: Metrics behind a scrape token, with low-cardinality labels

Status: accepted (Phase 13)

## Context
Metrics are needed to run the system (is publishing stuck? is the bank down? are captures slow?), but they describe the
WHOLE system, not one merchant, and a careless label can take the metrics system itself down.

## Decision
1. `/actuator/prometheus` is reachable only with the header `X-Metrics-Token` equal to `payforge.metrics.token`
   (`MetricsTokenAuthorization`, constant-time comparison). An unset token denies everyone: an empty secret never means
   "open". A merchant's own login does not open it. The header is custom because `Authorization` belongs to merchants.
2. Labels are small fixed sets only (payment status, capture outcome, webhook result). Never a merchant id, payment id,
   e-mail or card number. A test scrapes after creating a payment and asserts none of those appear; HTTP metrics use the route
   template (`/api/v1/payments/{id}`), not the real path.
3. The state of the outbox (waiting events, age of the oldest) and of the bank breaker are gauges read when scraped;
   the outbox query is cached for 5 s and uses the partial index on PENDING rows.
4. Business metrics are written where the event happens (`PaymentMetrics`, the webhook dispatcher); the application never
   calls Prometheus itself, only Micrometer's `MeterRegistry`, so the backend can change without touching them.
5. Tracing uses Micrometer Tracing with Brave (no exporter): trace ids exist to correlate log lines and travel in W3C
   `traceparent`; they are returned in `X-Trace-Id`. Everything is sampled because nothing is sent anywhere.
6. The dashboard's Metrics page reads a JSON digest (`/api/v1/ops/metrics`) that exists only where
   `payforge.metrics.summary-enabled=true` (dev, test, demo): cross-merchant numbers are not shown to merchants in production.

## Alternatives
- **Management on a separate port**: the usual alternative, easy to keep private on a private network. The token works on one
  port and also on a platform that exposes a single port (free hosts), at the cost of a secret to manage. Both can be combined.
- **IP allow-list for the scraper**: breaks behind load balancers and proxies (the client IP is the proxy).
- **OpenTelemetry SDK + collector**: the standard for production tracing; heavier (memory, exporter) than a free 512 MB host
  affords. Swapping Brave for the OTel bridge changes one dependency.
- **Per-merchant metrics (label = merchant)**: useful for support but unbounded cardinality; belongs in logs and the audit log.

## Consequences
- One shared secret to rotate. Prometheus must send it (`http_headers` in `prometheus.yml`).
- Percentile histograms add many series per timer; the capture timer is limited to 10 ms to 30 s and one outcome label.
- Counters named `*.created` are exported without the suffix by the Prometheus client (it reserves `_created`): the payments
  counter is therefore `payments.initiated` (`payments_initiated_total`).
