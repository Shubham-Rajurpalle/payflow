package com.payforge.payment;

import java.time.Instant;
import java.util.UUID;

/**
 * A payment as the API shows it. Amounts are in paise (1 rupee = 100 paise), never decimals.
 *
 * @param awaitingBank true while a request is with the bank and its outcome is not known yet
 * @param card brand and last four digits only, or null
 * @param nextAction what the merchant must do next (send the customer to a 3-D Secure challenge), or null
 */
public record PaymentResponse(UUID id, long amountPaise, long amountRefundedPaise, String currency,
		PaymentStatus status, boolean awaitingBank, String description, String failureReason, Card card,
		Instant createdAt, Instant updatedAt, NextAction nextAction) {

	public record Card(String brand, String last4) {
	}

	/** {@code type} is always "three_ds" for now; {@code token} identifies the challenge page: /api/v1/3ds/{token}. */
	public record NextAction(String type, String token, Instant expiresAt) {
	}

	PaymentResponse withNextAction(NextAction action) {
		return new PaymentResponse(id, amountPaise, amountRefundedPaise, currency, status, awaitingBank, description,
				failureReason, card, createdAt, updatedAt, action);
	}

	static PaymentResponse from(Payment payment) {
		Card card = payment.getCardLast4() == null ? null : new Card(payment.getCardBrand(), payment.getCardLast4());
		return new PaymentResponse(payment.getId(), payment.getAmountPaise(), payment.getAmountRefundedPaise(),
				payment.getCurrency(), payment.getStatus(), payment.getStatus().isAwaitingBank(),
				payment.getDescription(), payment.getFailureReason(), card, payment.getCreatedAt(),
				payment.getUpdatedAt(), null);
	}

}
