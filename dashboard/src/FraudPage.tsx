import { useCallback, useEffect, useState } from 'react'
import type { FormEvent } from 'react'
import { ApiError, createFraudRule, deleteFraudRule, fetchFraudRules } from './api'
import type { FraudRule } from './api'

const TYPES = ['AMOUNT_OVER', 'CARD_VELOCITY', 'MERCHANT_VELOCITY', 'BIN_BLOCKLIST']

function describe(rule: FraudRule): string {
  switch (rule.type) {
    case 'AMOUNT_OVER':
      return `amount over ₹${((rule.threshold ?? 0) / 100).toLocaleString('en-IN')}`
    case 'CARD_VELOCITY':
      return `same card more than ${rule.threshold} times in ${rule.windowSeconds} s`
    case 'MERCHANT_VELOCITY':
      return `more than ${rule.threshold} payments in ${rule.windowSeconds} s`
    default:
      return `card number starts with ${rule.binPrefix}`
  }
}

// Rules add up to a score: 50 or more asks the cardholder to verify (3-D Secure), 100 or more blocks the payment.
export default function FraudPage() {
  const [rules, setRules] = useState<FraudRule[]>([])
  const [type, setType] = useState('AMOUNT_OVER')
  const [rupees, setRupees] = useState('20000')
  const [count, setCount] = useState('3')
  const [windowSeconds, setWindowSeconds] = useState('60')
  const [bin, setBin] = useState('411111')
  const [score, setScore] = useState('60')
  const [message, setMessage] = useState<string | null>(null)

  const load = useCallback(() => fetchFraudRules().then(setRules).catch(() => undefined), [])

  useEffect(() => {
    const timer = setTimeout(load, 0)
    return () => clearTimeout(timer)
  }, [load])

  async function add(event: FormEvent) {
    event.preventDefault()
    setMessage(null)
    const rule: Record<string, unknown> = { type, score: Number(score), description: `${type} rule` }
    if (type === 'AMOUNT_OVER') rule.threshold = Math.round(Number(rupees) * 100)
    if (type === 'CARD_VELOCITY' || type === 'MERCHANT_VELOCITY') {
      rule.threshold = Number(count)
      rule.windowSeconds = Number(windowSeconds)
    }
    if (type === 'BIN_BLOCKLIST') rule.binPrefix = bin
    try {
      await createFraudRule(rule)
      await load()
    } catch (e) {
      setMessage(e instanceof ApiError ? e.message : 'Request failed')
    }
  }

  async function remove(id: string) {
    await deleteFraudRule(id).catch(() => undefined)
    await load()
  }

  return (
    <>
      <section className="card">
        <div className="card-head">
          <h2>Fraud rules</h2>
        </div>
        <p className="muted">
          Every payment is scored by these rules. Score 50 or more: the cardholder must verify (3-D Secure). Score 100 or
          more: blocked. Platform rules apply to everyone and cannot be changed.
        </p>
        <div className="table-scroll">
          <table className="table">
            <thead>
              <tr>
                <th>Rule</th>
                <th>Score</th>
                <th>Whose</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {rules.map((rule) => (
                <tr key={rule.id}>
                  <td>{describe(rule)}</td>
                  <td>+{rule.score}</td>
                  <td>{rule.platformRule ? 'platform' : 'yours'}</td>
                  <td className="actions">
                    {!rule.platformRule && (
                      <button type="button" onClick={() => remove(rule.id)}>
                        Remove
                      </button>
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </section>

      <section className="card">
        <div className="card-head">
          <h2>Add a rule</h2>
        </div>
        <form className="form form-inline" onSubmit={add}>
          <label className="field">
            <span>Type</span>
            <select value={type} onChange={(e) => setType(e.target.value)}>
              {TYPES.map((t) => (
                <option key={t}>{t}</option>
              ))}
            </select>
          </label>
          {type === 'AMOUNT_OVER' && (
            <label className="field">
              <span>Amount over (₹)</span>
              <input type="number" min="1" value={rupees} onChange={(e) => setRupees(e.target.value)} />
            </label>
          )}
          {(type === 'CARD_VELOCITY' || type === 'MERCHANT_VELOCITY') && (
            <>
              <label className="field">
                <span>More than (times)</span>
                <input type="number" min="1" value={count} onChange={(e) => setCount(e.target.value)} />
              </label>
              <label className="field">
                <span>Within (seconds)</span>
                <input type="number" min="1" value={windowSeconds} onChange={(e) => setWindowSeconds(e.target.value)} />
              </label>
            </>
          )}
          {type === 'BIN_BLOCKLIST' && (
            <label className="field">
              <span>Card starts with</span>
              <input value={bin} onChange={(e) => setBin(e.target.value)} maxLength={8} />
            </label>
          )}
          <label className="field">
            <span>Score (1 to 200)</span>
            <input type="number" min="1" max="200" value={score} onChange={(e) => setScore(e.target.value)} />
          </label>
          <button type="submit" className="primary">
            Add rule
          </button>
        </form>
        {message && (
          <p className="form-error" role="alert">
            {message}
          </p>
        )}
      </section>
    </>
  )
}
