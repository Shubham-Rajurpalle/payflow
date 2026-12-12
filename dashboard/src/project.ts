// Everything that is specific to this project lives here, so the status page
// itself stays generic.

export const project = {
  name: 'PayForge',
  tagline: 'Payment gateway: merchant dashboard',
  backendUrl: 'http://localhost:8080',
  startCommand: './mvnw spring-boot:run',
  currentPhase: 10,
  links: [
    { label: 'Swagger UI', href: 'http://localhost:8080/swagger-ui' },
    { label: 'Health JSON', href: '/actuator/health' },
    { label: 'Meta JSON', href: '/api/v1/meta' },
    { label: 'Payment states JSON', href: '/api/v1/payment-states' },
  ],
  phases: [
    'Project setup',
    'Domain model, schema, state machine',
    'Authentication and authorization',
    'Payments API and the fake acquirer',
    'Idempotency',
    'Locking and concurrency',
    'Transactional outbox and Kafka',
    'Webhooks',
    'Rate limiting',
    'Resilience around the acquirer',
    'Fraud rules and 3-D Secure',
    'Settlement and reconciliation',
    'Audit log and disputes',
    'Observability',
    'Merchant dashboard',
    'API docs and the demo',
    'Load test',
    'Deployment',
    'Production verification',
    'Final documentation',
  ],
}
