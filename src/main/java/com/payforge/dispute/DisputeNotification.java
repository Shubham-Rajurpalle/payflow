package com.payforge.dispute;

import java.util.UUID;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * What the bank tells us when a cardholder challenges a payment.
 *
 * @param externalId the BANK's id for the dispute: the same notification sent twice (banks do retry) carries the
 * same id and must create one dispute, not two
 * @param amountPaise the disputed amount; empty means the whole payment
 */
public record DisputeNotification(@NotBlank @Size(max = 80) String externalId, @NotNull UUID paymentId,
		@Positive Long amountPaise, @NotNull DisputeReason reason) {
}
