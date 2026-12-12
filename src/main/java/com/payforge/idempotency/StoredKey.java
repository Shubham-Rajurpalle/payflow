package com.payforge.idempotency;

import java.time.OffsetDateTime;
import java.util.UUID;

record StoredKey(UUID id, UUID merchantId, String requestHash, String status, Integer responseStatus,
		String responseBody, String responseLocation, UUID resourceId, OffsetDateTime createdAt,
		OffsetDateTime expiresAt) {

	static final String PROCESSING = "PROCESSING";

	static final String COMPLETED = "COMPLETED";

	static final String FAILED = "FAILED";

}
