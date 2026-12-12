# Phase 13: observability

## 1. What was built and how it flows
```
request -> ServerHttpObservationFilter (opens a trace + span, reads W3C "traceparent")
        -> TraceIdFilter (puts the trace id in the X-Trace-Id response header)
        -> security -> controller -> services    (every log line carries the trace id from the MDC)
meters:  PaymentService  -> payments_initiated_total{status}, payments_capture_duration_seconds{outcome} (histogram)
         OutboxMetrics    -> outbox_events_pending, outbox_lag_seconds           (read from the database when scraped)
         WebhookDispatcher -> webhook_deliveries_total{result=delivered|retry|failed}
         ResilienceConfig -> acquirer_circuit_state (0/1/2), acquirer_circuit_failure_rate, acquirer_calls_refused_total
Prometheus (every 15 s) --X-Metrics-Token--> GET /actuator/prometheus  -> Grafana "PayForge" dashboard (12 panels)
dashboard page "Metrics" -> GET /api/v1/ops/metrics (digest of the same meters; dev/demo only)
```
Run it: `./mvnw spring-boot:run`, then `docker compose -f compose.observability.yaml up -d`; Grafana at http://localhost:3000 (admin/admin), Prometheus targets at http://localhost:9090/targets.
Quick look without Docker: `curl -H "X-Metrics-Token: dev-metrics-token" http://localhost:8080/actuator/prometheus`.

## 2. Classes and annotations used for the first time
| Name | What / why |
|---|---|
| `MeterRegistry`, `Counter`, `Timer`, `Gauge` | Micrometer's vendor-neutral meters. A counter only goes up; a timer records durations (count, sum, max, histogram); a gauge reports a value read at scrape time. |
| `Timer.Sample` | Start now, stop later with the timer chosen at the end: the outcome tag (captured / pending / declined / error) is only known after the call. |
| `publishPercentileHistogram()` | Exports cumulative buckets so Prometheus can compute p95/p99 and add them across instances. Client-side percentiles cannot be averaged. |
| `MeterBinder` | A bean that registers meters when the registry starts: used for the outbox and breaker gauges. |
| `AuthorizationManager<RequestAuthorizationContext>` | A custom "may this request pass?" rule plugged into `.access(...)` in the filter chain. |
| `OncePerRequestFilter` + `@Order` | `TraceIdFilter`: one run per request, placed after the observation filter so a span exists. |
| `Tracer` (`micrometer-tracing-bridge-brave`) | The current span's trace id. Brave is the light tracer: ids and propagation, no exporter. |
| `management.tracing.sampling.probability` | Fraction of traces recorded; 1.0 because nothing is exported. |
| `@PostConstruct` | Registers the three webhook counters at 0 so graphs have a line before the first delivery. |

## 3. Decisions
See [ADR 011](../adr/011-metrics-token-and-low-cardinality.md). Two lessons from the build:
- The Prometheus client reserves the suffix `_created`: `payments.created` was silently exported as `payments_total`, so the counter is named `payments.initiated`. A test scrapes the real text and would catch a rename.
- Spring Boot's test support switches every metrics exporter off, so `/actuator/prometheus` answered 404 in tests until `management.prometheus.metrics.export.enabled: true` was set in `application-test.yaml`.

## 4. Tests (13 new)
- The token guard: right token allowed; wrong, short, missing, empty token denied; an unset or blank configured token denies everyone; a merchant login does not open the metrics.
- Scrape: Prometheus text format, custom metrics present (`payments_initiated_total{status}`, capture histogram with `outcome`, outbox lag and pending, breaker state/failure rate/refused, webhook results at 0), circuit closed in tests, a failed payment increments only its own status.
- No payment id, merchant id, e-mail or card number appears anywhere in the scrape; HTTP routes use `{id}` templates.
- The digest endpoint needs a login and returns counts, latency and breaker state.
- Every response carries `X-Trace-Id`; an incoming `traceparent` trace id is kept and echoed; error responses carry it too.

## 5. Interview questions
1. **Metrics, logs, traces: what is each for?** Metrics: cheap aggregated numbers over time (is it slow? how often?). Logs: detailed events (what happened to this request?). Traces: one request's path across services. A trace id in the logs ties the last two together.
2. **Why is high cardinality dangerous?** Every distinct label combination is a separate time series stored in memory and disk. A payment id as a label means millions of series and a dead Prometheus.
3. **Counter, gauge, timer, histogram: when each?** Counter for events (only up); gauge for a current level (queue length); timer for durations; histogram buckets so percentiles can be computed and aggregated.
4. **Why percentiles and not the average?** The average hides the slow tail that users feel; p95/p99 expose it.
5. **Why histogram buckets instead of client-side percentiles?** Percentiles cannot be averaged across instances; buckets can be summed first, then turned into a percentile.
6. **What is the RED method?** Rate, Errors, Duration per service; the HTTP panels follow it (requests/s by outcome, p95 latency).
7. **How do you alert on the outbox?** On the lag gauge staying above a threshold for several minutes (not on a single spike): publishing is stuck.
8. **Why protect /actuator/prometheus, and how?** It reveals traffic volumes, endpoints and internals. A scrape token (constant-time compare, unset = deny) here; a private management port or network policy are the alternatives.
9. **What does a trace id give a support engineer?** The customer quotes `X-Trace-Id`; one search shows every log line of that request, in order.
10. **Why not use the average of two instances' p95?** A percentile of percentiles is meaningless; aggregate the raw buckets and compute once.

## 6. Differences from the reference
Brave instead of the OpenTelemetry SDK (no exporter, small footprint); a token-guarded metrics endpoint; `payments.initiated` instead of `payments.created`; a JSON digest and dashboard page; the Grafana dashboard is provisioned from `ops/grafana/dashboards/payforge.json`. Not verified against a live Grafana in this session: the compose file validates (`docker compose config`) and the dashboard JSON parses, but the Grafana and Prometheus images were not pulled.

## Check yourself
1. Why does the capture timer take its `outcome` tag only when it stops, and what are the four values?
2. Prometheus shows `outbox_lag_seconds` rising steadily while `payments_initiated_total` is flat. Which component is the first suspect and why?
3. A teammate wants a `merchant_id` label "to see per-merchant traffic". What goes wrong and what would you use instead?
4. What happens to `/actuator/prometheus` if `METRICS_TOKEN` is forgotten in production?
5. A request carries `traceparent: 00-<trace>-<span>-01`. Where does that trace id appear afterwards?
