import { Fragment, useCallback, useEffect, useState } from 'react'
import type { FormEvent } from 'react'
import {
  ApiError,
  capturePayment,
  createPayment,
  fetchAssessment,
  fetchActivity,
  fetchPaymentHistory,
  fetchPayments,
  fetchTestCards,
  refundPayment,
  voidPayment,
} from './api'
import type { ActivityItem, HistoryEvent, Payment, TestCard } from './api'
import { useLoggedIn } from './session'
import { watchLive } from './live'
import BankCard from './BankCard'

const STATUSES = ['', 'REQUIRES_ACTION', 'AUTHORIZED', 'CAPTURED', 'FAILED', 'VOIDED', 'PARTIALLY_REFUNDED', 'REFUNDED', 'PROCESSING', 'CAPTURE_PENDING']

const rupees = (paise: number) => `₹${(paise / 100).toLocaleString('en-IN', { minimumFractionDigits: 2 })}`

function tone(status: string) {
  if (['CAPTURED', 'AUTHORIZED', 'SETTLED', 'REFUNDED', 'PARTIALLY_REFUNDED'].includes(status)) return 'good'
  if (['FAILED', 'DISPUTED', 'DISPUTE_LOST'].includes(status)) return 'bad'
  return 'muted'
}

function Payments() {
  const [cards, setCards] = useState<TestCard[]>([])
  const [amount, setAmount] = useState('499')
  const [description, setDescription] = useState('Order #1001')
  const [cardNumber, setCardNumber] = useState('4111111111111111')
  const [filter, setFilter] = useState('')
  const [items, setItems] = useState<Payment[]>([])
  const [cursor, setCursor] = useState<string | null>(null)
  const [message, setMessage] = useState<string | null>(null)
  const [history, setHistory] = useState<{ id: string; events: HistoryEvent[] } | null>(null)
  const [busy, setBusy] = useState(false)
  const [activity, setActivity] = useState<ActivityItem[]>([])
  const [live, setLive] = useState(false)

  const load = useCallback(async () => {
    try {
      const page = await fetchPayments(filter, null)
      setItems(page.items)
      setCursor(page.nextCursor)
      setActivity(await fetchActivity())
    } catch (caught) {
      setMessage(caught instanceof ApiError ? caught.message : 'The backend did not answer')
    }
  }, [filter])

  useEffect(() => {
    const timer = setTimeout(load, 0)
    return () => clearTimeout(timer)
  }, [load])

  // Live updates: the server says "this payment changed" and the list reloads itself. The 3-second polling below
  // stays as the fallback for when the stream is down.
  useEffect(() => {
    let pending: ReturnType<typeof setTimeout> | undefined
    const stop = watchLive(
      () => {
        // Several events arrive together (authorized, captured...): reload once.
        clearTimeout(pending)
        pending = setTimeout(load, 300)
      },
      setLive,
    )
    return () => {
      clearTimeout(pending)
      stop()
    }
  }, [load])

  // The feed is filled asynchronously (Kafka), so look again a moment after each action.
  useEffect(() => {
    const timer = setInterval(() => fetchActivity().then(setActivity).catch(() => undefined), 3000)
    return () => clearInterval(timer)
  }, [])

  useEffect(() => {
    fetchTestCards().then(setCards).catch(() => undefined)
  }, [])

  async function act(work: () => Promise<unknown>) {
    setBusy(true)
    setMessage(null)
    try {
      await work()
    } catch (caught) {
      setMessage(caught instanceof ApiError ? `${caught.message} (${caught.code})` : 'Request failed')
    } finally {
      setBusy(false)
      await load()
    }
  }

  const create = (event: FormEvent) => {
    event.preventDefault()
    return act(() => createPayment(Math.round(Number(amount) * 100), description, cardNumber))
  }

  async function more() {
    if (!cursor) return
    const page = await fetchPayments(filter, cursor)
    setItems((current) => [...current, ...page.items])
    setCursor(page.nextCursor)
  }

  async function showRisk(id: string) {
    try {
      const a = await fetchAssessment(id)
      setMessage(`Risk ${a.decision} (score ${a.score}): ${a.reasons.join('; ')}`)
    } catch {
      setMessage('No risk signals were recorded for this payment.')
    }
  }

  async function showHistory(id: string) {
    if (history?.id === id) return setHistory(null)
    setHistory({ id, events: await fetchPaymentHistory(id) })
  }

  return (
    <>
      <BankCard />

      <section className="card">
        <div className="card-head">
          <h2>Create a payment</h2>
        </div>
        <p className="muted">
          The card number decides what the pretend bank does, so every outcome (decline, timeout, refused refund) can be
          tried from here.
        </p>
        <form className="form form-inline" onSubmit={create}>
          <label className="field">
            <span>Amount (₹)</span>
            <input type="number" min="1" step="0.01" value={amount} onChange={(e) => setAmount(e.target.value)} required />
          </label>
          <label className="field">
            <span>Description</span>
            <input value={description} onChange={(e) => setDescription(e.target.value)} maxLength={255} />
          </label>
          <label className="field">
            <span>Test card</span>
            <select value={cardNumber} onChange={(e) => setCardNumber(e.target.value)}>
              {cards.map((card) => (
                <option key={card.name} value={card.number}>
                  {card.number.slice(-4)} · {card.behaviour}
                </option>
              ))}
            </select>
          </label>
          <button type="submit" className="primary" disabled={busy}>
            Pay
          </button>
        </form>
        {message && (
          <p className="form-error" role="alert">
            {message}
          </p>
        )}
      </section>

      <section className="card">
        <div className="card-head">
          <h2>Payments</h2>
          <span className={`pill pill-${live ? 'good' : 'muted'}`} title="Updates arrive by themselves while this is green">
            {live ? 'live' : 'offline'}
          </span>
          <select value={filter} onChange={(e) => setFilter(e.target.value)} aria-label="Filter by status">
            {STATUSES.map((status) => (
              <option key={status} value={status}>
                {status || 'All statuses'}
              </option>
            ))}
          </select>
        </div>
        {items.length === 0 && <p className="muted">No payments yet.</p>}
        {items.length > 0 && (
          <div className="table-scroll">
            <table className="table">
              <thead>
                <tr>
                  <th>When</th>
                  <th>Amount</th>
                  <th>Card</th>
                  <th>Status</th>
                  <th>Actions</th>
                </tr>
              </thead>
              <tbody>
                {items.map((payment) => (
                  <Fragment key={payment.id}>
                    <tr>
                      <td>{new Date(payment.createdAt).toLocaleString()}</td>
                      <td>
                        {rupees(payment.amountPaise)}
                        {payment.amountRefundedPaise > 0 && (
                          <span className="muted"> (−{rupees(payment.amountRefundedPaise)})</span>
                        )}
                      </td>
                      <td>{payment.card ? `${payment.card.brand} ••${payment.card.last4}` : ''}</td>
                      <td>
                        <span className={`pill pill-${tone(payment.status)}`}>{payment.status}</span>
                        {payment.failureReason && <span className="muted"> {payment.failureReason}</span>}
                      </td>
                      <td className="actions">
                        {payment.status === 'AUTHORIZED' && (
                          <>
                            <button type="button" disabled={busy} onClick={() => act(() => capturePayment(payment.id))}>
                              Capture
                            </button>
                            <button type="button" disabled={busy} onClick={() => act(() => voidPayment(payment.id))}>
                              Void
                            </button>
                          </>
                        )}
                        {['CAPTURED', 'PARTIALLY_REFUNDED'].includes(payment.status) && (
                          <button type="button" disabled={busy} onClick={() => act(() => refundPayment(payment.id, null))}>
                            Refund rest
                          </button>
                        )}
                        {payment.status === 'REQUIRES_ACTION' && payment.nextAction && (
                          <a className="button" href={`#3ds/${payment.nextAction.token}`}>
                            Verify (3-D Secure)
                          </a>
                        )}
                        <button type="button" onClick={() => showRisk(payment.id)}>
                          Risk
                        </button>
                        <button type="button" onClick={() => showHistory(payment.id)}>
                          History
                        </button>
                      </td>
                    </tr>
                    {history?.id === payment.id && (
                      <tr>
                        <td colSpan={5}>
                          <ol className="plain-list">
                            {history.events.map((event, index) => (
                              <li key={index}>
                                {event.from ?? 'start'} → <strong>{event.to}</strong>
                                {event.reason && <span className="muted"> ({event.reason})</span>}
                              </li>
                            ))}
                          </ol>
                        </td>
                      </tr>
                    )}
                  </Fragment>
                ))}
              </tbody>
            </table>
          </div>
        )}
        {cursor && (
          <div className="card-foot">
            <button type="button" onClick={more}>
              Load more
            </button>
          </div>
        )}
      </section>
      <section className="card">
        <div className="card-head">
          <h2>Activity</h2>
        </div>
        <p className="muted">Events from Kafka, one per state change, newest first.</p>
        {activity.length === 0 && <p className="muted">Nothing yet.</p>}
        <ul className="plain-list">
          {activity.map((item) => (
            <li key={item.id}>
              <span className="muted">{new Date(item.createdAt).toLocaleTimeString()}</span> {item.summary}{' '}
              <code>{item.type}</code>
            </li>
          ))}
        </ul>
      </section>
    </>
  )
}

export default function PaymentsPage() {
  if (!useLoggedIn()) {
    return (
      <section className="card">
        <p>
          <a href="#account">Log in</a> to create and manage payments.
        </p>
      </section>
    )
  }
  return <Payments />
}
