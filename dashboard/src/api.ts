// Typed wrappers around the public backend endpoints.
// Paths are relative: in dev Vite proxies them to the backend (see vite.config.ts).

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

async function getJson<T>(path: string, acceptStatuses: number[] = []): Promise<T> {
  const response = await fetch(path, { headers: { Accept: 'application/json' } })
  // Actuator answers 503 with a normal JSON body when a component is DOWN,
  // so that status is still a readable answer, not a failure to reach the app.
  if (!response.ok && !acceptStatuses.includes(response.status)) {
    throw new Error(`${path} answered ${response.status}`)
  }
  return (await response.json()) as T
}

export interface PaymentState {
  status: string
  terminal: boolean
  next: string[]
}

export const fetchHealth = () => getJson<Health>('/actuator/health', [503])
export const fetchMeta = () => getJson<Meta>('/api/v1/meta')
export const fetchPaymentStates = () => getJson<PaymentState[]>('/api/v1/payment-states')
