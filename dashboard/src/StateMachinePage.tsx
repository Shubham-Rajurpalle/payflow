import { useEffect, useState } from 'react'
import { fetchPaymentStates } from './api'
import type { PaymentState } from './api'

type Load = { state: 'loading' } | { state: 'failed' } | { state: 'ok'; states: PaymentState[] }

const START = 'INITIATED'

const label = (status: string) => status.replaceAll('_', ' ')

export default function StateMachinePage() {
  const [load, setLoad] = useState<Load>({ state: 'loading' })
  // The path walked so far, e.g. INITIATED, PROCESSING, AUTHORIZED.
  const [trail, setTrail] = useState<string[]>([START])

  useEffect(() => {
    let cancelled = false
    fetchPaymentStates()
      .then((states) => {
        if (!cancelled) setLoad({ state: 'ok', states })
      })
      .catch(() => {
        if (!cancelled) setLoad({ state: 'failed' })
      })
    // If the user leaves this screen before the answer arrives, ignore the answer.
    return () => {
      cancelled = true
    }
  }, [])

  if (load.state === 'loading') {
    return (
      <section className="card">
        <p className="muted">Loading the state machine …</p>
      </section>
    )
  }

  if (load.state === 'failed') {
    return (
      <section className="card">
        <div className="notice">
          <p>
            Could not load <code>/api/v1/payment-states</code>. Is the backend running?
          </p>
        </div>
      </section>
    )
  }

  const byStatus = new Map(load.states.map((entry) => [entry.status, entry]))
  const current = byStatus.get(trail[trail.length - 1])
  if (!current) return null

  return (
    <>
      <section className="card">
        <div className="card-head">
          <h2>Walk a payment through its life</h2>
          <button type="button" onClick={() => setTrail([START])} disabled={trail.length === 1}>
            Start again
          </button>
        </div>

        <ol className="trail" aria-label="Path so far">
          {trail.map((status, index) => (
            <li key={index} className={index === trail.length - 1 ? 'chip chip-current' : 'chip'}>
              {label(status)}
            </li>
          ))}
        </ol>

        {current.terminal ? (
          <p className="muted">
            <strong>{label(current.status)}</strong> is a terminal state: nothing may follow it. Any further move is
            rejected with HTTP 409.
          </p>
        ) : (
          <>
            <p className="muted">
              From <strong>{label(current.status)}</strong> the only legal moves are:
            </p>
            <div className="moves">
              {current.next.map((next) => (
                <button key={next} type="button" className="move" onClick={() => setTrail([...trail, next])}>
                  {label(next)}
                </button>
              ))}
            </div>
          </>
        )}
      </section>

      <section className="card">
        <div className="card-head">
          <h2>The whole transition table</h2>
          <span className="muted">{load.states.length} states</span>
        </div>
        <table className="transitions">
          <thead>
            <tr>
              <th scope="col">From</th>
              <th scope="col">May go to</th>
            </tr>
          </thead>
          <tbody>
            {load.states.map((entry) => (
              <tr key={entry.status} className={entry.status === current.status ? 'row-current' : undefined}>
                <th scope="row">{label(entry.status)}</th>
                <td>
                  {entry.terminal ? (
                    <span className="pill pill-muted">TERMINAL</span>
                  ) : (
                    entry.next.map((next) => (
                      <span key={next} className="chip">
                        {label(next)}
                      </span>
                    ))
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
        <p className="muted table-note">
          This table is served by the backend from the same enum the code enforces, so it cannot drift from the real
          rules.
        </p>
      </section>
    </>
  )
}
