import { useEffect, useState } from 'react'
import type { FormEvent } from 'react'
import { ApiError, fetchChallenge, submitChallenge } from './api'
import type { Challenge, ChallengeResult } from './api'

// What the CARDHOLDER sees: their bank's "enter the code" screen. It needs no login; the token in the link is
// the only credential. In a real integration the merchant's site would send the customer here.
export default function ThreeDsPage({ token }: { token: string }) {
  const [challenge, setChallenge] = useState<Challenge | null>(null)
  const [code, setCode] = useState('')
  const [result, setResult] = useState<ChallengeResult | null>(null)
  const [message, setMessage] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  useEffect(() => {
    fetchChallenge(token)
      .then(setChallenge)
      .catch((e) => setMessage(e instanceof ApiError ? e.message : 'Cannot load the challenge'))
  }, [token])

  async function submit(event: FormEvent) {
    event.preventDefault()
    setBusy(true)
    setMessage(null)
    try {
      const outcome = await submitChallenge(token, code)
      setResult(outcome)
      setCode('')
      if (outcome.status === 'PENDING') setMessage(`That code is wrong. ${outcome.attemptsLeft} attempts left.`)
    } catch (e) {
      setMessage(e instanceof ApiError ? e.message : 'Request failed')
    } finally {
      setBusy(false)
    }
  }

  const finished = result !== null && result.status !== 'PENDING'

  return (
    <section className="card">
      <div className="card-head">
        <h2>Verify this payment</h2>
        <span className="pill pill-muted">pretend bank</span>
      </div>
      {challenge && (
        <p>
          Your bank needs to confirm a payment of{' '}
          <strong>
            {(challenge.amountPaise / 100).toLocaleString('en-IN', { style: 'currency', currency: challenge.currency })}
          </strong>{' '}
          on the card ending <strong>{challenge.cardLast4}</strong>.
        </p>
      )}
      {challenge?.hint && <p className="muted">{challenge.hint}</p>}
      {!finished && (
        <form className="form form-inline" onSubmit={submit}>
          <label className="field">
            <span>One-time code</span>
            <input value={code} onChange={(e) => setCode(e.target.value)} inputMode="numeric" maxLength={6} required />
          </label>
          <button type="submit" className="primary" disabled={busy || challenge === null}>
            Confirm
          </button>
        </form>
      )}
      {finished && (
        <p role="status">
          Challenge {result.status.toLowerCase()}. The payment is now <strong>{result.paymentStatus}</strong>.{' '}
          <a href="#payments">Back to payments</a>
        </p>
      )}
      {message && (
        <p className="form-error" role="alert">
          {message}
        </p>
      )}
    </section>
  )
}
