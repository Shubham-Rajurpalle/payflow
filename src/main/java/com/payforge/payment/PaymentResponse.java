package com.payforge.payment;

import java.time.Instant;
import java.util.UUID;

/** A payment as the API shows it. Amounts are in paise (1 rupee = 100 paise), never decimals. */
public record PaymentResponse(UUID id, long amountPaise, String currency, PaymentStatus status, String description,
		String failureReason, Instant createdAt, Instant updatedAt) {

	static PaymentResponse from(Payment payment) {
		return new PaymentResponse(payment.getId(), payment.getAmountPaise(), payment.getCurrency(),
				payment.getStatus(), payment.getDescription(), payment.getFailureReason(), payment.getCreatedAt(),
				payment.getUpdatedAt());
	}

}
