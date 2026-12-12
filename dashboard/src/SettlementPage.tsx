import { useCallback, useEffect, useState } from 'react'
import { ApiError, fetchSettlementRecords, fetchSettlementReport, runSettlementNow } from './api'
import type { BatchResult, SettlementRecord, SettlementReport } from './api'

const rupees = (paise: number | null) =>
  paise === null ? '' : `₹${(paise / 100).toLocaleString('en-IN', { minimumFractionDigits: 2 })}`

function tone(status: string) {
  if (status === 'MATCHED') return 'good'
  if (status === 'PENDING') return 'muted'
  return 'bad'
}

// The bank pays out in batches; this page shows what has been paid, what is still owed and what does not add up.
export default function SettlementPage() {
  const [report, setReport] = useState<SettlementReport | null>(null)
  const [records, setRecords] = useState<SettlementRecord[]>([])
  const [batch, setBatch] = useState<BatchResult | null>(null)
  const [message, setMessage] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  const load = useCallback(async () => {
    setReport(await fetchSettlementReport().catch(() => null))
    setRecords(await fetchSettlementRecords().catch(() => []))
  }, [])

  useEffect(() => {
    const timer = setTimeout(load, 0)
    return () => clearTimeout(timer)
  }, [load])

  async function run(anomalies: boolean) {
    setBusy(true)
    setMessage(null)
    try {
      setBatch(await runSettlementNow(anomalies))
    } catch (e) {
      setMessage(e instanceof ApiError ? e.message : 'The simulator is only available in dev and demo builds')
    } finally {
      setBusy(false)
      await load()
    }
  }

  return (
    <>
      <section className="card">
        <div className="card-head">
          <h2>Settlement</h2>
        </div>
        <p className="muted">
          Every captured payment is an expected payout. Each night the bank sends a file of what it paid; we compare it line
          by line. Capture some payments on the Payments page, then run the job.
        </p>
        <div className="actions">
          <button type="button" className="primary" disabled={busy} onClick={() => run(false)}>
            Run settlement (clean file)
          </button>
          <button type="button" disabled={busy} onClick={() => run(true)}>
            Run settlement (file with problems)
          </button>
        </div>
        {message && (
          <p className="form-error" role="alert">
            {message}
          </p>
        )}
        {batch && (
          <p role="status">
            {batch.status}: {batch.rows} lines, {batch.matched} matched, {batch.amountMismatch} amount mismatch,{' '}
            {batch.inDbOnly} due but missing, {batch.inFileOnly} unknown{batch.alreadyProcessed ? ' (this file was already processed)' : ''}.
          </p>
        )}
        {report && (
          <ul className="stats">
            {Object.entries(report.countByStatus).map(([status, count]) => (
              <li key={status}>
                <span className={`pill pill-${tone(status)}`}>{status}</span> {count}
              </li>
            ))}
            <li>Waiting for payout: {rupees(report.pendingPaise)}</li>
            <li>
              Paid so far: {rupees(report.matchedGrossPaise)} − fees {rupees(report.feesPaise)} = {rupees(report.netPaise)}
            </li>
          </ul>
        )}
      </section>

      <section className="card">
        <div className="card-head">
          <h2>Payouts</h2>
        </div>
        {records.length === 0 && <p className="muted">No captured payments yet.</p>}
        {records.length > 0 && (
          <div className="table-scroll">
            <table className="table">
              <thead>
                <tr>
                  <th>Payment</th>
                  <th>Status</th>
                  <th>Expected</th>
                  <th>Bank paid</th>
                  <th>Fee</th>
                  <th>Net</th>
                </tr>
              </thead>
              <tbody>
                {records.map((r) => (
                  <tr key={r.id}>
                    <td>{r.reference.slice(8, 16)}…</td>
                    <td>
                      <span className={`pill pill-${tone(r.status)}`}>{r.status}</span>
                    </td>
                    <td>{rupees(r.expectedAmountPaise)}</td>
                    <td>{rupees(r.fileAmountPaise)}</td>
                    <td>{rupees(r.feePaise)}</td>
                    <td>{rupees(r.netPaise)}</td>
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
