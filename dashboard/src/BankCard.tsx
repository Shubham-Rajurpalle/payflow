import { useEffect, useState } from 'react'
import { fetchBankHealth, setBankMode } from './api'
import type { BankHealth } from './api'

const MODES: [string, string][] = [
  ['HEALTHY', 'Healthy'],
  ['SLOW', 'Slow (8 s)'],
  ['DOWN', 'Down'],
  ['LOST_ANSWERS', 'Answers get lost'],
]

// The pretend bank's remote control and the protection around it: circuit breaker, bulkhead.
export default function BankCard() {
  const [health, setHealth] = useState<BankHealth | null>(null)
  const [message, setMessage] = useState<string | null>(null)

  useEffect(() => {
    const load = () => fetchBankHealth().then(setHealth).catch(() => undefined)
    const first = setTimeout(load, 0)
    const timer = setInterval(load, 2000)
    return () => {
      clearTimeout(first)
      clearInterval(timer)
    }
  }, [])

  async function choose(mode: string) {
    try {
      await setBankMode(mode)
      setMessage(`The pretend bank is now: ${mode}`)
    } catch {
      setMessage('The simulator is only available in dev and demo builds')
    }
  }

  return (
    <section className="card">
      <div className="card-head">
        <h2>Bank connection</h2>
        {health && (
          <span className={`pill pill-${health.circuit === 'CLOSED' ? 'good' : health.circuit === 'OPEN' ? 'bad' : 'muted'}`}>
            circuit {health.circuit}
          </span>
        )}
      </div>
      <p className="muted">
        Make the pretend bank misbehave, then create payments. Timeouts leave a payment waiting (202) and the resolver
        settles it later by asking the bank; enough failures open the circuit and requests fail fast.
      </p>
      <div className="actions">
        {MODES.map(([mode, label]) => (
          <button key={mode} type="button" onClick={() => choose(mode)}>
            {label}
          </button>
        ))}
      </div>
      {message && <p className="muted">{message}</p>}
      {health && (
        <p className="muted">
          failure rate {health.failureRatePercent.toFixed(0)} % of the last {health.callsInWindow} calls · refused by circuit{' '}
          {health.refusedByCircuit} · free bulkhead slots {health.freeBulkheadSlots}
        </p>
      )}
    </section>
  )
}
