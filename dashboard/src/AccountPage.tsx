import { useEffect, useState } from 'react'
import type { FormEvent } from 'react'
import { ApiError, fetchMe, login, logout, signup } from './api'
import type { Merchant } from './api'
import { useLoggedIn } from './session'
import RateLimitCard from './RateLimitCard'

type Mode = 'login' | 'signup'

function AuthForm() {
  const [mode, setMode] = useState<Mode>('login')
  const [email, setEmail] = useState('')
  const [password, setPassword] = useState('')
  const [businessName, setBusinessName] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<ApiError | null>(null)

  async function submit(event: FormEvent) {
    event.preventDefault()
    setBusy(true)
    setError(null)
    try {
      if (mode === 'login') await login(email, password)
      else await signup(email, password, businessName)
      // No navigation needed: saving the session flips useLoggedIn() and the page re-renders.
    } catch (caught) {
      setError(caught instanceof ApiError ? caught : new ApiError(0, 'unreachable', 'The backend did not answer'))
    } finally {
      setBusy(false)
    }
  }

  const fieldError = (field: string) => error?.fieldErrors.find((candidate) => candidate.field === field)?.message

  return (
    <section className="card">
      <div className="card-head">
        <h2>{mode === 'login' ? 'Log in' : 'Create a merchant account'}</h2>
      </div>

      <form className="form" onSubmit={submit}>
        {mode === 'signup' && (
          <label className="field">
            <span>Business name</span>
            <input value={businessName} onChange={(e) => setBusinessName(e.target.value)} required maxLength={200} />
            {fieldError('businessName') && <small className="field-error">{fieldError('businessName')}</small>}
          </label>
        )}
        <label className="field">
          <span>Email</span>
          <input type="email" value={email} onChange={(e) => setEmail(e.target.value)} required autoComplete="email" />
          {fieldError('email') && <small className="field-error">{fieldError('email')}</small>}
        </label>
        <label className="field">
          <span>Password</span>
          <input
            type="password"
            value={password}
            onChange={(e) => setPassword(e.target.value)}
            required
            autoComplete={mode === 'login' ? 'current-password' : 'new-password'}
          />
          {mode === 'signup' && !fieldError('password') && <small className="muted">At least 10 characters.</small>}
          {fieldError('password') && <small className="field-error">{fieldError('password')}</small>}
        </label>

        {error && error.fieldErrors.length === 0 && (
          <p className="form-error" role="alert">
            {error.message} <code>{error.code}</code>
          </p>
        )}

        <div className="form-actions">
          <button type="submit" className="primary" disabled={busy}>
            {busy ? 'Please wait…' : mode === 'login' ? 'Log in' : 'Create account'}
          </button>
          <button
            type="button"
            className="link"
            onClick={() => {
              setMode(mode === 'login' ? 'signup' : 'login')
              setError(null)
            }}
          >
            {mode === 'login' ? 'New here? Create an account' : 'Already have an account? Log in'}
          </button>
        </div>
      </form>
    </section>
  )
}

function Profile() {
  const [merchant, setMerchant] = useState<Merchant | null>(null)
  const [failed, setFailed] = useState(false)

  useEffect(() => {
    let cancelled = false
    fetchMe()
      .then((me) => !cancelled && setMerchant(me))
      .catch(() => !cancelled && setFailed(true))
    return () => {
      cancelled = true
    }
  }, [])

  return (
    <>
      <section className="card">
        <div className="card-head">
          <h2>Your account</h2>
          <button type="button" onClick={() => logout()}>
            Log out
          </button>
        </div>
        {failed && <p className="muted">Could not load the profile. Is the backend running?</p>}
        {!merchant && !failed && <p className="muted">Loading…</p>}
        {merchant && (
          <dl className="facts">
            <div>
              <dt>Business</dt>
              <dd>{merchant.businessName}</dd>
            </div>
            <div>
              <dt>Email</dt>
              <dd>{merchant.email}</dd>
            </div>
            <div>
              <dt>Status</dt>
              <dd>{merchant.status}</dd>
            </div>
            <div>
              <dt>Merchant id</dt>
              <dd>
                <code>{merchant.id}</code>
              </dd>
            </div>
          </dl>
        )}
      </section>

      <section className="card">
        <div className="card-head">
          <h2>How this login works</h2>
        </div>
        <ul className="plain-list">
          <li>
            Logging in returned two tokens. The <strong>access token</strong> (a JWT, valid 15 minutes) is sent with
            every request as <code>Authorization: Bearer …</code> and is kept only in this page's memory.
          </li>
          <li>
            The <strong>refresh token</strong> (valid 14 days) is kept in the browser's local storage. When the access
            token expires, the dashboard swaps the refresh token for a new pair without asking for the password.
          </li>
          <li>
            Each refresh token works <strong>once</strong>. Using an old one again ends the session: that is how a
            stolen token gets noticed.
          </li>
          <li>
            <strong>Log out</strong> revokes the refresh token on the server, so it cannot be used from anywhere.
          </li>
        </ul>
      </section>
      <RateLimitCard />
    </>
  )
}

export default function AccountPage() {
  return useLoggedIn() ? <Profile /> : <AuthForm />
}
