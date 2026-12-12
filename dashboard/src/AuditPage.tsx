import { useEffect, useState } from 'react'
import { fetchAuditLog } from './api'
import type { AuditItem } from './api'

// Who did what to which thing, from where, and whether it worked. Failures are here too.
export default function AuditPage() {
  const [entries, setEntries] = useState<AuditItem[]>([])

  useEffect(() => {
    const timer = setTimeout(() => fetchAuditLog().then(setEntries).catch(() => setEntries([])), 0)
    return () => clearTimeout(timer)
  }, [])

  return (
    <section className="card">
      <div className="card-head">
        <h2>Audit log</h2>
      </div>
      <p className="muted">Every sensitive action on your account, newest first. Rows are only ever added, never changed.</p>
      {entries.length === 0 && <p className="muted">Nothing yet.</p>}
      {entries.length > 0 && (
        <div className="table-scroll">
          <table className="table">
            <thead>
              <tr>
                <th>When</th>
                <th>Action</th>
                <th>By</th>
                <th>Result</th>
                <th>Details</th>
                <th>IP</th>
              </tr>
            </thead>
            <tbody>
              {entries.map((e) => (
                <tr key={e.id}>
                  <td>{new Date(e.occurredAt).toLocaleString()}</td>
                  <td>
                    {e.action}
                    {e.resourceId && <span className="muted"> {e.resourceId.slice(0, 8)}</span>}
                  </td>
                  <td>{e.actorType}</td>
                  <td>
                    <span className={`pill pill-${e.outcome === 'SUCCESS' ? 'good' : 'bad'}`}>{e.outcome}</span>
                    {e.errorCode && <span className="muted"> {e.errorCode}</span>}
                  </td>
                  <td>{e.details}</td>
                  <td>{e.ip}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </section>
  )
}
