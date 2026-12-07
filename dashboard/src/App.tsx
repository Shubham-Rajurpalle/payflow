import { useCallback, useEffect, useState } from 'react'
import { fetchHealth, fetchMeta } from './api'
import type { Health, HealthStatus, Meta } from './api'
import { project } from './project'

const REFRESH_MS = 5000

type Snapshot =
  | { state: 'loading' }
  | { state: 'unreachable'; checkedAt: Date }
  | { state: 'ok'; health: Health; meta: Meta; checkedAt: Date }

function StatusPill({ status }: { status: HealthStatus | 'UNREACHABLE' | 'CHECKING' }) {
  const tone = status === 'UP' ? 'good' : status === 'CHECKING' ? 'muted' : 'bad'
  return <span className={`pill pill-${tone}`}>{status.replaceAll('_', ' ')}</span>
}

// Actuator names are technical ("db", "diskSpace"); give the common ones a readable label.
const COMPONENT_LABELS: Record<string, string> = {
  db: 'PostgreSQL',
  r2dbc: 'PostgreSQL (R2DBC)',
  redis: 'Redis',
  diskSpace: 'Disk space',
  livenessState: 'Liveness',
  readinessState: 'Readiness',
  ping: 'Ping',
  ssl: 'SSL certificates',
}

function summarise(details?: Record<string, unknown>): string {
  if (!details) return ''
  const parts: string[] = []
  if (typeof details.database === 'string') parts.push(details.database)
  if (typeof details.version === 'string') parts.push(`v${details.version}`)
  if (typeof details.free === 'number') parts.push(`${(details.free / 1024 ** 3).toFixed(0)} GB free`)
  return parts.join(' · ')
}

export default function App() {
  const [snapshot, setSnapshot] = useState<Snapshot>({ state: 'loading' })

  const refresh = useCallback(async () => {
    try {
      const [health, meta] = await Promise.all([fetchHealth(), fetchMeta()])
      setSnapshot({ state: 'ok', health, meta, checkedAt: new Date() })
    } catch {
      setSnapshot({ state: 'unreachable', checkedAt: new Date() })
    }
  }, [])

  useEffect(() => {
    // Defer the first check by a tick so state is only ever set from a callback.
    const first = setTimeout(refresh, 0)
    const timer = setInterval(refresh, REFRESH_MS)
    return () => {
      clearTimeout(first)
      clearInterval(timer)
    }
  }, [refresh])

  const overall =
    snapshot.state === 'loading' ? 'CHECKING' : snapshot.state === 'unreachable' ? 'UNREACHABLE' : snapshot.health.status

  return (
    <div className="page">
      <header className="header">
        <div>
          <h1>{project.name}</h1>
          <p className="tagline">{project.tagline}</p>
        </div>
        <span className="phase-badge">
          Phase {project.currentPhase} of {project.phases.length - 1}
        </span>
      </header>

      <section className="card">
        <div className="card-head">
          <h2>Backend</h2>
          <StatusPill status={overall} />
        </div>

        {snapshot.state === 'loading' && <p className="muted">Checking {project.backendUrl} …</p>}

        {snapshot.state === 'unreachable' && (
          <div className="notice">
            <p>
              Nothing answered at <code>{project.backendUrl}</code>. Start the backend from the project folder:
            </p>
            <pre>{project.startCommand}</pre>
            <p className="muted">This page retries every {REFRESH_MS / 1000} seconds.</p>
          </div>
        )}

        {snapshot.state === 'ok' && (
          <dl className="facts">
            <div>
              <dt>Application</dt>
              <dd>{snapshot.meta.name}</dd>
            </div>
            <div>
              <dt>Version</dt>
              <dd>{snapshot.meta.version}</dd>
            </div>
            <div>
              <dt>Profile</dt>
              <dd>{snapshot.meta.activeProfiles.join(', ') || 'none'}</dd>
            </div>
            <div>
              <dt>Server time (UTC)</dt>
              <dd>{snapshot.meta.serverTime.replace('T', ' ').slice(0, 19)}</dd>
            </div>
          </dl>
        )}

        <div className="card-foot">
          <span className="muted">
            {snapshot.state !== 'loading' && `Last checked ${snapshot.checkedAt.toLocaleTimeString()}`}
          </span>
          <button type="button" onClick={refresh}>
            Check now
          </button>
        </div>
      </section>

      {snapshot.state === 'ok' && (
        <section className="card">
          <div className="card-head">
            <h2>Health components</h2>
          </div>
          {snapshot.health.components ? (
            <ul className="components">
              {Object.entries(snapshot.health.components).map(([name, component]) => (
                <li key={name}>
                  <span className="component-name">{COMPONENT_LABELS[name] ?? name}</span>
                  <span className="muted component-detail">{summarise(component.details)}</span>
                  <StatusPill status={component.status} />
                </li>
              ))}
            </ul>
          ) : (
            <p className="muted">
              The backend is not showing component details (it does only in the dev profile).
            </p>
          )}
        </section>
      )}

      <section className="card">
        <div className="card-head">
          <h2>Try it</h2>
        </div>
        <ul className="links">
          {project.links.map((link) => (
            <li key={link.href}>
              <a href={link.href} target="_blank" rel="noreferrer">
                {link.label}
              </a>
            </li>
          ))}
        </ul>
      </section>

      <section className="card">
        <div className="card-head">
          <h2>Build progress</h2>
        </div>
        <ol className="phases" start={0}>
          {project.phases.map((title, index) => (
            <li
              key={title}
              className={index < project.currentPhase ? 'done' : index === project.currentPhase ? 'current' : 'todo'}
            >
              {title}
            </li>
          ))}
        </ol>
      </section>
    </div>
  )
}
