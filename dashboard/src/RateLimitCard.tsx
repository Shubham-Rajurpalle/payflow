import { useState } from 'react'
import { probeRateLimit } from './api'
import type { RateLimitProbe } from './api'

// Lets you see the token bucket work: 40 requests at the same instant against a bucket of 20 (STARTER).
export default function RateLimitCard() {
  const [result, setResult] = useState<RateLimitProbe | null>(null)
  const [busy, setBusy] = useState(false)

  async function run() {
    setBusy(true)
    try {
      setResult(await probeRateLimit(40))
    } finally {
      setBusy(false)
    }
  }

  return (
    <section className="card">
      <div className="card-head">
        <h2>Rate limit</h2>
        <button type="button" disabled={busy} onClick={run}>
          Send 40 requests at once
        </button>
      </div>
      <p className="muted">
        Each plan has a bucket of tokens (STARTER: 20, refilled at 5 per second). A request takes one; with none left the
        answer is <code>429</code> with a <code>Retry-After</code> header.
      </p>
      {result && (
        <p>
          <strong>{result.allowed}</strong> allowed, <strong>{result.limited}</strong> refused (429) in {result.millis} ms.
          Bucket size: {result.limit ?? '?'}
          {result.retryAfter && <> · try again in {result.retryAfter} s</>}
        </p>
      )}
    </section>
  )
}
