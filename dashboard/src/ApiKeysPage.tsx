import { useCallback, useEffect, useState } from 'react'
import type { FormEvent } from 'react'
import { ApiError, createApiKey, fetchApiKeys, revokeApiKey } from './api'
import type { ApiKey, CreatedApiKey } from './api'
import { project } from './project'
import { useLoggedIn } from './session'

function when(iso: string | null): string {
  return iso ? new Date(iso).toLocaleString() : 'never'
}

function NewSecret({ created, onDismiss }: { created: CreatedApiKey; onDismiss: () => void }) {
  const [copied, setCopied] = useState(false)
  const curl = `curl -H "Authorization: Bearer ${created.secret}" ${project.backendUrl}/api/v1/merchants/me`

  async function copy() {
    await navigator.clipboard.writeText(created.secret)
    setCopied(true)
  }

  return (
    <section className="card card-highlight">
      <div className="card-head">
        <h2>Copy the secret for “{created.name}” now</h2>
        <button type="button" onClick={onDismiss}>
          I saved it
        </button>
      </div>
      <p>
        This is the <strong>only time</strong> it is shown. The server keeps just a SHA-256 hash of it, so nobody (not
        even PayForge) can show it again. Lost it? Revoke the key and create a new one.
      </p>
      <div className="secret-row">
        <code className="secret">{created.secret}</code>
        <button type="button" onClick={copy}>
          {copied ? 'Copied' : 'Copy'}
        </button>
      </div>
      <p className="muted">Try it from a terminal:</p>
      <pre>{curl}</pre>
    </section>
  )
}

function Keys() {
  const [keys, setKeys] = useState<ApiKey[] | null>(null)
  const [name, setName] = useState('')
  const [created, setCreated] = useState<CreatedApiKey | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const [confirming, setConfirming] = useState<string | null>(null)

  const reload = useCallback(async () => {
    try {
      setKeys(await fetchApiKeys())
    } catch (caught) {
      setError(caught instanceof ApiError ? caught.message : 'The backend did not answer')
    }
  }, [])

  useEffect(() => {
    // Deferred by a tick so state is only ever set from a callback, never during render.
    const timer = setTimeout(reload, 0)
    return () => clearTimeout(timer)
  }, [reload])

  async function create(event: FormEvent) {
    event.preventDefault()
    setBusy(true)
    setError(null)
    try {
      setCreated(await createApiKey(name))
      setName('')
      await reload()
    } catch (caught) {
      setError(caught instanceof ApiError ? (caught.fieldErrors[0]?.message ?? caught.message) : 'Request failed')
    } finally {
      setBusy(false)
    }
  }

  async function revoke(key: ApiKey) {
    // Revoking breaks whatever server uses the key, so it takes two clicks:
    // the first arms the button, the second does it.
    if (confirming !== key.id) {
      setConfirming(key.id)
      return
    }
    setConfirming(null)
    await revokeApiKey(key.id).catch(() => undefined)
    if (created?.id === key.id) setCreated(null)
    await reload()
  }

  return (
    <>
      {created && <NewSecret created={created} onDismiss={() => setCreated(null)} />}

      <section className="card">
        <div className="card-head">
          <h2>Create an API key</h2>
        </div>
        <p className="muted">
          An API key is what your <em>server</em> uses to call PayForge. Give each server its own key, so one can be
          revoked without touching the others.
        </p>
        <form className="form form-inline" onSubmit={create}>
          <label className="field">
            <span>Name</span>
            <input
              value={name}
              onChange={(e) => setName(e.target.value)}
              placeholder="production server"
              required
              maxLength={100}
            />
          </label>
          <button type="submit" className="primary" disabled={busy}>
            Create key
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
          <h2>Your keys</h2>
          <span className="muted">{keys ? `${keys.filter((key) => !key.revokedAt).length} active` : ''}</span>
        </div>
        {keys === null && <p className="muted">Loading…</p>}
        {keys?.length === 0 && <p className="muted">No keys yet.</p>}
        {keys && keys.length > 0 && (
          <div className="table-scroll">
            <table className="table">
              <thead>
                <tr>
                  <th>Name</th>
                  <th>Key id (public)</th>
                  <th>Created</th>
                  <th>Last used</th>
                  <th>Status</th>
                  <th />
                </tr>
              </thead>
              <tbody>
                {keys.map((key) => (
                  <tr key={key.id}>
                    <td>{key.name}</td>
                    <td>
                      <code>{key.keyId}</code>
                    </td>
                    <td>{when(key.createdAt)}</td>
                    <td>{when(key.lastUsedAt)}</td>
                    <td>
                      {key.revokedAt ? (
                        <span className="pill pill-bad">REVOKED</span>
                      ) : (
                        <span className="pill pill-good">ACTIVE</span>
                      )}
                    </td>
                    <td>
                      {!key.revokedAt && (
                        <button type="button" onClick={() => revoke(key)} onBlur={() => setConfirming(null)}>
                          {confirming === key.id ? 'Click again to revoke' : 'Revoke'}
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

export default function ApiKeysPage() {
  if (!useLoggedIn()) {
    return (
      <section className="card">
        <div className="card-head">
          <h2>API keys</h2>
        </div>
        <p>
          <a href="#account">Log in</a> to create and manage API keys.
        </p>
      </section>
    )
  }
  return <Keys />
}
