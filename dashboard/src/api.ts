// Typed wrappers around the backend endpoints.
//
// In dev the paths are relative and Vite proxies them to the backend (see
// vite.config.ts), so the browser sees one origin and CORS is not involved.
// A deployed dashboard sets VITE_API_URL to the API's address instead.

import { clearSession, getAccessToken, getRefreshToken, saveSession } from './session'

export const API_URL: string = import.meta.env.VITE_API_URL ?? ''

export type HealthStatus = 'UP' | 'DOWN' | 'OUT_OF_SERVICE' | 'UNKNOWN'

export interface HealthComponent {
  status: HealthStatus
  details?: Record<string, unknown>
}

export interface Health {
  status: HealthStatus
  // Present only when the backend runs with show-details (the dev profile).
  components?: Record<string, HealthComponent>
}

export interface Meta {
  name: string
  version: string
  activeProfiles: string[]
  serverTime: string
}

export interface PaymentState {
  status: string
  terminal: boolean
  next: string[]
}

export interface Tokens {
  accessToken: string
  tokenType: string
  expiresIn: number
  refreshToken: string
}

export interface Merchant {
  id: string
  email: string
  businessName: string
  status: string
  createdAt: string
}

export interface ApiKey {
  id: string
  keyId: string
  name: string
  createdAt: string
  lastUsedAt: string | null
  revokedAt: string | null
}

export interface CreatedApiKey {
  id: string
  keyId: string
  name: string
  secret: string
  createdAt: string
}

/** The backend's error body (RFC 9457 problem details), as an exception. */
export class ApiError extends Error {
  readonly status: number
  // Stable, machine-readable ("email_taken"). Branch on this, show `message` to people.
  readonly code: string
  readonly fieldErrors: { field: string; message: string }[]

  constructor(status: number, code: string, message: string, fieldErrors: { field: string; message: string }[] = []) {
    super(message)
    this.status = status
    this.code = code
    this.fieldErrors = fieldErrors
  }
}

async function toApiError(response: Response): Promise<ApiError> {
  try {
    const problem = await response.json()
    return new ApiError(
      response.status,
      problem.code ?? 'error',
      problem.detail ?? `Request failed (${response.status})`,
      problem.errors ?? [],
    )
  } catch {
    return new ApiError(response.status, 'error', `Request failed (${response.status})`)
  }
}

interface Options {
  method?: string
  body?: unknown
  // Send the access token (and refresh it when needed). False for public endpoints.
  auth?: boolean
  // Statuses that still carry a normal JSON body.
  acceptStatuses?: number[]
  // Extra headers, e.g. Idempotency-Key. The same object is reused when a request is
  // re-sent after a token refresh, so the retry carries the SAME key.
  headers?: Record<string, string>
}

function send(path: string, { method = 'GET', body, auth = false, headers: extra }: Options): Promise<Response> {
  const headers: Record<string, string> = { Accept: 'application/json', ...extra }
  if (body !== undefined) headers['Content-Type'] = 'application/json'
  const token = getAccessToken()
  if (auth && token) headers.Authorization = `Bearer ${token}`
  return fetch(API_URL + path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) })
}

// One refresh at a time. A refresh token works exactly once, and the backend treats
// a second use as theft and ends the session. Two components loading at the same
// moment (or React StrictMode running an effect twice) must therefore share a single
// refresh call instead of each sending their own.
let refreshInFlight: Promise<boolean> | null = null

function refreshSession(): Promise<boolean> {
  refreshInFlight ??= (async () => {
    const refreshToken = getRefreshToken()
    if (!refreshToken) return false
    try {
      const response = await send('/api/v1/auth/refresh', { method: 'POST', body: { refreshToken } })
      if (!response.ok) {
        // 401: the session is over on the server. Anything else (a 500, say) is not
        // a reason to throw the login away.
        if (response.status === 401) clearSession()
        return false
      }
      saveSession((await response.json()) as Tokens)
      return true
    } catch {
      return false
    } finally {
      refreshInFlight = null
    }
  })()
  return refreshInFlight
}

async function request<T>(path: string, options: Options = {}): Promise<T> {
  // After a page reload there is a refresh token but no access token yet.
  if (options.auth && !getAccessToken()) await refreshSession()

  let response = await send(path, options)
  // The access token expired (they last 15 minutes): get a new one and retry once.
  if (response.status === 401 && options.auth && (await refreshSession())) {
    response = await send(path, options)
  }
  if (!response.ok && !options.acceptStatuses?.includes(response.status)) {
    throw await toApiError(response)
  }
  return (response.status === 204 ? undefined : await response.json()) as T
}

// Actuator answers 503 with a normal JSON body when a component is DOWN,
// so that status is still a readable answer, not a failure to reach the app.
export const fetchHealth = () => request<Health>('/actuator/health', { acceptStatuses: [503] })
export const fetchMeta = () => request<Meta>('/api/v1/meta')
export const fetchPaymentStates = () => request<PaymentState[]>('/api/v1/payment-states')

export async function signup(email: string, password: string, businessName: string) {
  saveSession(
    await request<Tokens>('/api/v1/auth/signup', { method: 'POST', body: { email, password, businessName } }),
  )
}

export async function login(email: string, password: string) {
  saveSession(await request<Tokens>('/api/v1/auth/login', { method: 'POST', body: { email, password } }))
}

export async function logout() {
  const refreshToken = getRefreshToken()
  // Forget the tokens locally first, so the user is logged out even if the call fails.
  clearSession()
  if (refreshToken) {
    await request<void>('/api/v1/auth/logout', { method: 'POST', body: { refreshToken } }).catch(() => undefined)
  }
}

export const fetchMe = () => request<Merchant>('/api/v1/merchants/me', { auth: true })
export const fetchApiKeys = () => request<ApiKey[]>('/api/v1/api-keys', { auth: true })
export const createApiKey = (name: string) =>
  request<CreatedApiKey>('/api/v1/api-keys', { method: 'POST', body: { name }, auth: true })
export const revokeApiKey = (id: string) => request<void>(`/api/v1/api-keys/${id}`, { method: 'DELETE', auth: true })

export interface Payment {
  id: string
  amountPaise: number
  amountRefundedPaise: number
  currency: string
  status: string
  awaitingBank: boolean
  description: string | null
  failureReason: string | null
  card: { brand: string; last4: string } | null
  // Set while the payment waits for the cardholder: send them to #3ds/<token>.
  nextAction: { type: string; token: string; expiresAt: string } | null
  createdAt: string
}

export interface Refund {
  id: string
  paymentId: string
  amountPaise: number
  status: string
  reason: string | null
  failureReason: string | null
}

export interface PageOf<T> {
  items: T[]
  nextCursor: string | null
  hasMore: boolean
}

export interface TestCard {
  name: string
  number: string
  behaviour: string
}

export interface HistoryEvent {
  from: string | null
  to: string
  reason: string | null
  at: string
}

export const fetchTestCards = () => request<TestCard[]>('/api/v1/test-cards')
export const fetchPayments = (status: string, cursor: string | null) => {
  const query = new URLSearchParams({ limit: '10' })
  if (status) query.set('status', status)
  if (cursor) query.set('cursor', cursor)
  return request<PageOf<Payment>>(`/api/v1/payments?${query}`, { auth: true })
}
// One key per user ACTION (a click), not per HTTP attempt: if the network drops the answer and the
// request is sent again with the same key, the server returns the first result instead of charging twice.
const newKey = () => ({ 'Idempotency-Key': crypto.randomUUID() })

export const createPayment = (amountPaise: number, description: string, cardNumber: string) =>
  request<Payment>('/api/v1/payments', {
    method: 'POST',
    auth: true,
    headers: newKey(),
    body: {
      amountPaise,
      currency: 'INR',
      description: description || undefined,
      card: { number: cardNumber, expMonth: 12, expYear: new Date().getFullYear() + 5, cvv: '123' },
    },
  })
export const capturePayment = (id: string) =>
  request<Payment>(`/api/v1/payments/${id}/capture`, { method: 'POST', auth: true, headers: newKey(), body: {} })
export const voidPayment = (id: string) =>
  request<Payment>(`/api/v1/payments/${id}/void`, { method: 'POST', auth: true, headers: newKey(), body: {} })
export const refundPayment = (id: string, amountPaise: number | null) =>
  request<Refund>(`/api/v1/payments/${id}/refunds`, {
    method: 'POST',
    auth: true,
    headers: newKey(),
    body: amountPaise ? { amountPaise } : {},
  })
export const fetchPaymentHistory = (id: string) =>
  request<HistoryEvent[]>(`/api/v1/payments/${id}/history`, { auth: true })

export interface ActivityItem {
  id: string
  paymentId: string
  type: string
  summary: string
  createdAt: string
}

// Built on the server from Kafka events (outbox -> Kafka -> consumer), so it trails the action by about a second.
export const fetchActivity = () => request<ActivityItem[]>('/api/v1/activity?limit=15', { auth: true })

export interface WebhookEndpoint {
  id: string
  url: string
  description: string | null
  eventTypes: string[]
  active: boolean
  createdAt: string
}

export interface CreatedWebhookEndpoint extends WebhookEndpoint {
  secret: string
}

export interface WebhookDelivery {
  id: string
  endpointId: string
  eventType: string
  status: string
  attempts: number
  nextAttemptAt: string
  lastStatusCode: number | null
  lastError: string | null
  createdAt: string
  deliveredAt: string | null
}

export const fetchWebhookEndpoints = () => request<WebhookEndpoint[]>('/api/v1/webhook-endpoints', { auth: true })
export const createWebhookEndpoint = (url: string, eventTypes: string[]) =>
  request<CreatedWebhookEndpoint>('/api/v1/webhook-endpoints', { method: 'POST', auth: true, body: { url, eventTypes } })
export const deleteWebhookEndpoint = (id: string) =>
  request<void>(`/api/v1/webhook-endpoints/${id}`, { method: 'DELETE', auth: true })
export const testWebhookEndpoint = (id: string) =>
  request<WebhookDelivery>(`/api/v1/webhook-endpoints/${id}/test`, { method: 'POST', auth: true, body: {} })
export const fetchWebhookDeliveries = () => request<WebhookDelivery[]>('/api/v1/webhook-deliveries?limit=20', { auth: true })
export const replayWebhookDelivery = (id: string) =>
  request<WebhookDelivery>(`/api/v1/webhook-deliveries/${id}/replay`, { method: 'POST', auth: true, body: {} })

export interface RateLimitProbe {
  sent: number
  allowed: number
  limited: number
  limit: string | null
  retryAfter: string | null
  millis: number
}

// Fires `count` requests at once and reports how many the rate limiter let through. Reads the headers
// directly, which the normal request() helper hides.
export async function probeRateLimit(count: number): Promise<RateLimitProbe> {
  if (!getAccessToken()) await refreshSession()
  const started = performance.now()
  const responses = await Promise.all(Array.from({ length: count }, () => send('/api/v1/merchants/me', { auth: true })))
  const limited = responses.filter((r) => r.status === 429)
  return {
    sent: count,
    allowed: responses.filter((r) => r.status === 200).length,
    limited: limited.length,
    limit: responses[0]?.headers.get('RateLimit-Limit') ?? null,
    retryAfter: limited[0]?.headers.get('Retry-After') ?? null,
    millis: Math.round(performance.now() - started),
  }
}

export interface BankHealth {
  circuit: string
  failureRatePercent: number
  callsInWindow: number
  refusedByCircuit: number
  freeBulkheadSlots: number
}

export const fetchBankHealth = () => request<BankHealth>('/api/v1/acquirer/status', { auth: true })
export const setBankMode = (mode: string) =>
  request<{ mode: string }>('/api/v1/dev/acquirer/mode', { method: 'POST', auth: true, body: { mode } })

export interface Challenge {
  status: string
  amountPaise: number
  currency: string
  cardLast4: string
  expiresAt: string
  attemptsLeft: number
  hint: string | null
}

export interface ChallengeResult {
  status: string
  attemptsLeft: number
  paymentStatus: string
}

// The cardholder's page: no login, the token in the link is the credential.
export const fetchChallenge = (token: string) => request<Challenge>(`/api/v1/3ds/${token}`)
export const submitChallenge = (token: string, code: string) =>
  request<ChallengeResult>(`/api/v1/3ds/${token}/complete`, { method: 'POST', body: { code } })

export interface FraudRule {
  id: string
  type: string
  threshold: number | null
  windowSeconds: number | null
  binPrefix: string | null
  score: number
  enabled: boolean
  description: string
  platformRule: boolean
}

export interface Assessment {
  paymentId: string
  score: number
  decision: string
  reasons: string[]
}

export const fetchFraudRules = () => request<FraudRule[]>('/api/v1/fraud/rules', { auth: true })
export const createFraudRule = (rule: Record<string, unknown>) =>
  request<FraudRule>('/api/v1/fraud/rules', { method: 'POST', auth: true, body: rule })
export const deleteFraudRule = (id: string) => request<void>(`/api/v1/fraud/rules/${id}`, { method: 'DELETE', auth: true })
export const fetchAssessment = (paymentId: string) =>
  request<Assessment>(`/api/v1/fraud/assessments/${paymentId}`, { auth: true })

export interface SettlementReport {
  countByStatus: Record<string, number>
  pendingPaise: number
  matchedGrossPaise: number
  feesPaise: number
  netPaise: number
  mismatchedPaise: number
}

export interface SettlementRecord {
  id: string
  reference: string
  status: string
  expectedAmountPaise: number | null
  fileAmountPaise: number | null
  feePaise: number | null
  netPaise: number | null
  dueDate: string | null
}

export interface BatchResult {
  status: string
  rows: number
  matched: number
  amountMismatch: number
  inDbOnly: number
  inFileOnly: number
  skipped: number
  alreadyProcessed: boolean
  error: string | null
}

export const fetchSettlementReport = () => request<SettlementReport>('/api/v1/settlements/report', { auth: true })
export const fetchSettlementRecords = () => request<SettlementRecord[]>('/api/v1/settlements/records?limit=30', { auth: true })
// Dev and demo only: the pretend bank writes today's file and we reconcile it (what the 02:00 job does).
export const runSettlementNow = (anomalies: boolean) =>
  request<BatchResult>('/api/v1/dev/settlement/run', { method: 'POST', auth: true, body: { anomalies } })

export interface DisputeItem {
  id: string
  paymentId: string
  amountPaise: number
  reason: string
  status: string
  respondBy: string
  evidence: string | null
  decidedAt: string | null
  createdAt: string
}

export interface AuditItem {
  id: string
  occurredAt: string
  actorType: string
  action: string
  resourceType: string | null
  resourceId: string | null
  outcome: string
  errorCode: string | null
  ip: string | null
  details: string | null
}

export const fetchDisputes = () => request<DisputeItem[]>('/api/v1/disputes?limit=30', { auth: true })
export const submitDisputeEvidence = (id: string, evidence: string) =>
  request<DisputeItem>(`/api/v1/disputes/${id}/evidence`, { method: 'POST', auth: true, body: { evidence } })
// Dev and demo only: the pretend bank opens and decides disputes on this merchant's own payments.
export const simulateDispute = (paymentId: string, reason: string) =>
  request<DisputeItem>('/api/v1/dev/disputes/open', { method: 'POST', auth: true, body: { paymentId, reason } })
export const simulateDisputeDecision = (id: string, outcome: 'WON' | 'LOST') =>
  request<DisputeItem>(`/api/v1/dev/disputes/${id}/decide`, { method: 'POST', auth: true, body: { outcome } })
export const fetchAuditLog = () => request<AuditItem[]>('/api/v1/audit-logs?limit=50', { auth: true })

export interface OpsMetrics {
  paymentsCreated: Record<string, number>
  captureLatency: { count: number; meanMillis: number; p95Millis: number; maxMillis: number }
  webhookDeliveries: Record<string, number>
  outboxPending: number
  outboxLagSeconds: number
  circuit: string
}

// A digest of the metrics (only in dev and demo builds; production reads them in Grafana).
export const fetchOpsMetrics = () => request<OpsMetrics>('/api/v1/ops/metrics', { auth: true })
