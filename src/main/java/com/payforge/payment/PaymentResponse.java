package com.payforge.payment;

import java.time.Instant;
import java.util.UUID;

/**
 * A payment as the API shows it. Amounts are in paise (1 rupee = 100 paise), never decimals.
 *
 * @param awaitingBank true while a request is with the bank and its outcome is not known yet
 * @param card brand and last four digits only, or null
 */
public record PaymentResponse(UUID id, long amountPaise, long amountRefundedPaise, String currency,
		PaymentStatus status, boolean awaitingBank, String description, String failureReason, Card card,
		Instant createdAt, Instant updatedAt) {

	public record Card(String brand, String last4) {
	}

	static PaymentResponse from(Payment payment) {
		Card card = payment.getCardLast4() == null ? null : new Card(payment.getCardBrand(), payment.getCardLast4());
		return new PaymentResponse(payment.getId(), payment.getAmountPaise(), payment.getAmountRefundedPaise(),
				payment.getCurrency(), payment.getStatus(), payment.getStatus().isAwaitingBank(),
				payment.getDescription(), payment.getFailureReason(), card, payment.getCreatedAt(),
				payment.getUpdatedAt());
	}

}
