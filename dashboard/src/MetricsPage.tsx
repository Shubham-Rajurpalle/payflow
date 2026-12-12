import { useCallback, useEffect, useState } from 'react'
import { fetchOpsMetrics } from './api'
import type { OpsMetrics } from './api'

const ms = (value: number) => `${value.toFixed(0)} ms`

// The numbers an operator watches, read from the same meters Prometheus scrapes at /actuator/prometheus.
export default function MetricsPage() {
  const [metrics, setMetrics] = useState<OpsMetrics | null>(null)
  const [unavailable, setUnavailable] = useState(false)

  const load = useCallback(async () => {
    try {
      setMetrics(await fetchOpsMetrics())
      setUnavailable(false)
    } catch {
      setUnavailable(true)
    }
  }, [])

  useEffect(() => {
    const first = setTimeout(load, 0)
    const timer = setInterval(load, 5000)
    return () => {
      clearTimeout(first)
      clearInterval(timer)
    }
  }, [load])

  if (unavailable) {
    return (
      <section className="card">
        <h2>Metrics</h2>
        <p className="muted">
          This digest is switched off here. In production the same numbers are scraped from /actuator/prometheus and shown in
          Grafana (see compose.observability.yaml).
        </p>
      </section>
    )
  }
  if (!metrics) return <p className="muted">Loading…</p>

  return (
    <>
      <section className="card">
        <div className="card-head">
          <h2>Payments initiated, by outcome</h2>
        </div>
        <ul className="stats">
          {Object.entries(metrics.paymentsCreated).map(([status, count]) => (
            <li key={status}>
              <span className="pill pill-muted">{status}</span> {count}
            </li>
          ))}
          {Object.keys(metrics.paymentsCreated).length === 0 && <li className="muted">None yet: create a payment first.</li>}
        </ul>
      </section>
      <section className="card">
        <div className="card-head">
          <h2>Capture latency</h2>
        </div>
        <ul className="stats">
          <li>{metrics.captureLatency.count} captures</li>
          <li>mean {ms(metrics.captureLatency.meanMillis)}</li>
          <li>p95 {ms(metrics.captureLatency.p95Millis)}</li>
          <li>max {ms(metrics.captureLatency.maxMillis)}</li>
        </ul>
      </section>
      <section className="card">
        <div className="card-head">
          <h2>Plumbing</h2>
        </div>
        <ul className="stats">
          <li>
            Bank circuit: <span className={`pill pill-${metrics.circuit === 'CLOSED' ? 'good' : 'bad'}`}>{metrics.circuit}</span>
          </li>
          <li>Events waiting to publish: {metrics.outboxPending}</li>
          <li>Oldest waiting: {metrics.outboxLagSeconds.toFixed(0)} s</li>
          {Object.entries(metrics.webhookDeliveries).map(([result, count]) => (
            <li key={result}>
              Webhooks {result}: {count}
            </li>
          ))}
        </ul>
      </section>
    </>
  )
}
