import { useCallback, useEffect, useState } from 'react'
import { ApiError, fetchDisputes, fetchPayments, simulateDispute, simulateDisputeDecision, submitDisputeEvidence } from './api'
import type { DisputeItem, Payment } from './api'

const rupees = (paise: number) => `₹${(paise / 100).toLocaleString('en-IN', { minimumFractionDigits: 2 })}`

function tone(status: string) {
  if (status === 'WON') return 'good'
  if (status === 'LOST') return 'bad'
  return 'muted'
}

// A cardholder challenges a payment: the merchant has until respondBy to send evidence, then the bank decides.
export default function DisputesPage() {
  const [disputes, setDisputes] = useState<DisputeItem[]>([])
  const [payments, setPayments] = useState<Payment[]>([])
  const [paymentId, setPaymentId] = useState('')
  const [evidence, setEvidence] = useState<Record<string, string>>({})
  const [message, setMessage] = useState<string | null>(null)

  const load = useCallback(async () => {
    setDisputes(await fetchDisputes().catch(() => []))
    // Only paid payments can be disputed.
    const page = await fetchPayments('', null).catch(() => null)
    setPayments((page?.items ?? []).filter((p) => ['CAPTURED', 'SETTLED', 'PARTIALLY_REFUNDED', 'REFUNDED'].includes(p.status)))
  }, [])

  useEffect(() => {
    const timer = setTimeout(load, 0)
    return () => clearTimeout(timer)
  }, [load])

  async function act(work: () => Promise<unknown>) {
    setMessage(null)
    try {
      await work()
    } catch (e) {
      setMessage(e instanceof ApiError ? e.message : 'Something went wrong')
    }
    await load()
  }

  return (
    <>
      <section className="card">
        <div className="card-head">
          <h2>Disputes</h2>
        </div>
        <p className="muted">
          A dispute is a cardholder telling their bank "I did not agree to this". The payment becomes DISPUTED (and cannot be
          refunded). You have 7 days to send evidence; with none, the dispute is lost. This build has no real bank, so you can
          play it below.
        </p>
        <div className="actions">
          <select value={paymentId} onChange={(e) => setPaymentId(e.target.value)} aria-label="Payment to dispute">
            <option value="">Choose a paid payment…</option>
            {payments.map((p) => (
              <option key={p.id} value={p.id}>
                {rupees(p.amountPaise)} · {p.status} · {p.id.slice(0, 8)}
              </option>
            ))}
          </select>
          <button
            type="button"
            className="primary"
            disabled={!paymentId}
            onClick={() => act(() => simulateDispute(paymentId, 'PRODUCT_NOT_RECEIVED'))}
          >
            Bank: open a dispute
          </button>
        </div>
        {message && (
          <p className="form-error" role="alert">
            {message}
          </p>
        )}
      </section>

      <section className="card">
        <div className="card-head">
          <h2>Your disputes</h2>
        </div>
        {disputes.length === 0 && <p className="muted">No disputes.</p>}
        {disputes.map((d) => (
          <div key={d.id} className="dispute">
            <p>
              <span className={`pill pill-${tone(d.status)}`}>{d.status}</span> {rupees(d.amountPaise)} · {d.reason} · payment{' '}
              {d.paymentId.slice(0, 8)}
              {d.status === 'OPEN' && <> · answer before {new Date(d.respondBy).toLocaleString()}</>}
            </p>
            {d.evidence && <p className="muted">Your evidence: {d.evidence}</p>}
            {d.status === 'OPEN' && (
              <div className="actions">
                <input
                  value={evidence[d.id] ?? ''}
                  onChange={(e) => setEvidence({ ...evidence, [d.id]: e.target.value })}
                  placeholder="Evidence: delivery proof, invoice, chat…"
                  aria-label="Evidence"
                />
                <button type="button" disabled={!(evidence[d.id] ?? '').trim()} onClick={() => act(() => submitDisputeEvidence(d.id, evidence[d.id]))}>
                  Send evidence
                </button>
                <button type="button" onClick={() => act(() => simulateDisputeDecision(d.id, 'LOST'))}>
                  Bank: rule LOST
                </button>
              </div>
            )}
            {d.status === 'SUBMITTED' && (
              <div className="actions">
                <button type="button" onClick={() => act(() => simulateDisputeDecision(d.id, 'WON'))}>
                  Bank: rule WON
                </button>
                <button type="button" onClick={() => act(() => simulateDisputeDecision(d.id, 'LOST'))}>
                  Bank: rule LOST
                </button>
              </div>
            )}
          </div>
        ))}
      </section>
    </>
  )
}
