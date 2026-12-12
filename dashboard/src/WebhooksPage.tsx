import { useCallback, useEffect, useState } from 'react'
import type { FormEvent } from 'react'
import {
  ApiError,
  createWebhookEndpoint,
  deleteWebhookEndpoint,
  fetchWebhookDeliveries,
  fetchWebhookEndpoints,
  replayWebhookDelivery,
  testWebhookEndpoint,
} from './api'
import type { CreatedWebhookEndpoint, WebhookDelivery, WebhookEndpoint } from './api'
import { useLoggedIn } from './session'

const EVENTS = ['payment.authorized', 'payment.captured', 'payment.failed', 'payment.voided', 'payment.settled', 'payment.disputed', 'payment.dispute_won', 'payment.dispute_lost', 'refund.succeeded', 'refund.failed']

function Webhooks() {
  const [endpoints, setEndpoints] = useState<WebhookEndpoint[]>([])
  const [deliveries, setDeliveries] = useState<WebhookDelivery[]>([])
  const [url, setUrl] = useState('')
  const [selected, setSelected] = useState<string[]>([])
  const [created, setCreated] = useState<CreatedWebhookEndpoint | null>(null)
  const [error, setError] = useState<string | null>(null)

  const load = useCallback(async () => {
    try {
      setEndpoints(await fetchWebhookEndpoints())
      setDeliveries(await fetchWebhookDeliveries())
    } catch (caught) {
      setError(caught instanceof ApiError ? caught.message : 'The backend did not answer')
    }
  }, [])

  useEffect(() => {
    const first = setTimeout(load, 0)
    const again = setInterval(load, 4000)
    return () => {
      clearTimeout(first)
      clearInterval(again)
    }
  }, [load])

  async function act(work: () => Promise<unknown>) {
    setError(null)
    try {
      await work()
    } catch (caught) {
      setError(caught instanceof ApiError ? caught.message : 'Request failed')
    }
    await load()
  }

  const add = (event: FormEvent) => {
    event.preventDefault()
    return act(async () => {
      setCreated(await createWebhookEndpoint(url, selected))
      setUrl('')
    })
  }

  const toggle = (name: string) =>
    setSelected((current) => (current.includes(name) ? current.filter((n) => n !== name) : [...current, name]))

  return (
    <>
      {created && (
        <section className="card card-highlight">
          <div className="card-head">
            <h2>Signing secret for {created.url}</h2>
            <button type="button" onClick={() => setCreated(null)}>
              I saved it
            </button>
          </div>
          <p>
            Shown <strong>once</strong>. Use it to check the <code>PayForge-Signature</code> header of every webhook
            (<code>t=…,v1=HMAC-SHA256(secret, t + "." + body)</code>).
          </p>
          <code className="secret">{created.secret}</code>
        </section>
      )}

      <section className="card">
        <div className="card-head">
          <h2>Add a webhook endpoint</h2>
        </div>
        <p className="muted">
          PayForge sends a signed POST here for each payment event. Production allows https addresses on the public
          internet only; this local build also accepts http://localhost.
        </p>
        <form className="form" onSubmit={add}>
          <label className="field">
            <span>URL</span>
            <input value={url} onChange={(e) => setUrl(e.target.value)} placeholder="https://example.com/webhooks" required />
          </label>
          <fieldset className="checks">
            <legend>Events (none ticked = all)</legend>
            {EVENTS.map((name) => (
              <label key={name}>
                <input type="checkbox" checked={selected.includes(name)} onChange={() => toggle(name)} /> {name}
              </label>
            ))}
          </fieldset>
          <button type="submit" className="primary">
            Add endpoint
          </button>
        </form>
        {error && (
          <p className="form-error" role="alert">
            {error}
          </p>
        )}
      </section>

      <section className="card">
        <div className="card-head">
          <h2>Endpoints</h2>
        </div>
        {endpoints.length === 0 && <p className="muted">No endpoints yet.</p>}
        <ul className="plain-list">
          {endpoints.map((endpoint) => (
            <li key={endpoint.id}>
              <strong>{endpoint.url}</strong> <span className="muted">{endpoint.eventTypes.join(', ')}</span>{' '}
              <button type="button" onClick={() => act(() => testWebhookEndpoint(endpoint.id))}>
                Send test
              </button>{' '}
              <button type="button" onClick={() => act(() => deleteWebhookEndpoint(endpoint.id))}>
                Delete
              </button>
            </li>
          ))}
        </ul>
      </section>

      <section className="card">
        <div className="card-head">
          <h2>Deliveries</h2>
        </div>
        {deliveries.length === 0 && <p className="muted">Nothing sent yet.</p>}
        {deliveries.length > 0 && (
          <div className="table-scroll">
            <table className="table">
              <thead>
                <tr>
                  <th>Event</th>
                  <th>Status</th>
                  <th>Attempts</th>
                  <th>Last result</th>
                  <th />
                </tr>
              </thead>
              <tbody>
                {deliveries.map((d) => (
                  <tr key={d.id}>
                    <td>{d.eventType}</td>
                    <td>
                      <span className={`pill pill-${d.status === 'DELIVERED' ? 'good' : d.status === 'FAILED' ? 'bad' : 'muted'}`}>
                        {d.status}
                      </span>
                    </td>
                    <td>{d.attempts}</td>
                    <td className="muted">
                      {d.lastStatusCode ? `HTTP ${d.lastStatusCode}` : ''} {d.lastError ?? ''}
                      {d.status === 'PENDING' && d.attempts > 0 && ` · retry ${new Date(d.nextAttemptAt).toLocaleTimeString()}`}
                    </td>
                    <td>
                      {(d.status === 'FAILED' || d.status === 'DELIVERED') && (
                        <button type="button" onClick={() => act(() => replayWebhookDelivery(d.id))}>
                          Replay
                        </button>
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </section>
    </>
  )
}

export default function WebhooksPage() {
  if (!useLoggedIn()) {
    return (
      <section className="card">
        <p>
          <a href="#account">Log in</a> to manage webhooks.
        </p>
      </section>
    )
  }
  return <Webhooks />
}
