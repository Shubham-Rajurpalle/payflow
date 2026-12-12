package com.payforge.dispute;

import java.time.Instant;
import java.util.UUID;

/** A cardholder's challenge of a payment, as the API shows it. */
public record Dispute(UUID id, String externalId, UUID paymentId, UUID merchantId, long amountPaise, DisputeReason reason,
		DisputeStatus status, Instant respondBy, String evidence, Instant evidenceAt, Instant decidedAt, Instant createdAt) {
}
