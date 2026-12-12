package com.payforge.audit;

import java.time.Instant;
import java.util.UUID;

/** One row of the audit log as the API shows it. */
public record AuditEntry(UUID id, Instant occurredAt, UUID merchantId, String actorType, UUID actorId, String action,
		String resourceType, String resourceId, String outcome, String errorCode, String ip, String details) {
}
