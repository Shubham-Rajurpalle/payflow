import { useEffect, useState } from 'react'
import AccountPage from './AccountPage'
import ApiKeysPage from './ApiKeysPage'
import FraudPage from './FraudPage'
import PaymentsPage from './PaymentsPage'
import SettlementPage from './SettlementPage'
import DisputesPage from './DisputesPage'
import AuditPage from './AuditPage'
import MetricsPage from './MetricsPage'
import WebhooksPage from './WebhooksPage'
import { project } from './project'
import StateMachinePage from './StateMachinePage'
import StatusPage from './StatusPage'
import ThreeDsPage from './ThreeDsPage'

// One entry per screen. A phase that adds something visible adds a line here.
const PAGES = [
  { id: 'status', label: 'System status', render: () => <StatusPage /> },
  { id: 'states', label: 'Payment states', render: () => <StateMachinePage /> },
  { id: 'payments', label: 'Payments', render: () => <PaymentsPage /> },
  { id: 'settlement', label: 'Settlement', render: () => <SettlementPage /> },
  { id: 'disputes', label: 'Disputes', render: () => <DisputesPage /> },
  { id: 'fraud', label: 'Fraud rules', render: () => <FraudPage /> },
  { id: 'webhooks', label: 'Webhooks', render: () => <WebhooksPage /> },
  { id: 'account', label: 'Account', render: () => <AccountPage /> },
  { id: 'keys', label: 'API keys', render: () => <ApiKeysPage /> },
  { id: 'audit', label: 'Audit log', render: () => <AuditPage /> },
  { id: 'metrics', label: 'Metrics', render: () => <MetricsPage /> },
]

// The current screen lives in the URL hash (#states), so reload and the back
// button work without pulling in a router library for two screens.
function pageFromHash(): string {
  const id = window.location.hash.replace('#', '')
  // The cardholder's challenge page has a token in its address: #3ds/<token>. It is not a tab.
  if (id.startsWith('3ds/')) return id
  return PAGES.some((page) => page.id === id) ? id : PAGES[0].id
}

export default function App() {
  const [pageId, setPageId] = useState(pageFromHash)

  useEffect(() => {
    const onHashChange = () => setPageId(pageFromHash())
    window.addEventListener('hashchange', onHashChange)
    return () => window.removeEventListener('hashchange', onHashChange)
  }, [])

  const challengeToken = pageId.startsWith('3ds/') ? pageId.slice(4) : null
  const page = PAGES.find((candidate) => candidate.id === pageId) ?? PAGES[0]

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

      <nav className="tabs" aria-label="Screens">
        {PAGES.map((candidate) => (
          <a
            key={candidate.id}
            href={`#${candidate.id}`}
            className={candidate.id === page.id && !challengeToken ? 'tab tab-active' : 'tab'}
            aria-current={candidate.id === page.id ? 'page' : undefined}
          >
            {candidate.label}
          </a>
        ))}
      </nav>

      {challengeToken ? <ThreeDsPage token={challengeToken} /> : page.render()}
    </div>
  )
}
