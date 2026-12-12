package com.payforge.payment;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * Body of POST /api/v1/payments.
 *
 * amountPaise is a Long (the object), not a long: a missing JSON field would silently
 * become 0 in a primitive, and "0" would then fail @Positive with a confusing message.
 * With the wrapper it is null and @NotNull says "must not be null".
 *
 * @Valid on card tells the validator to go into the nested record; without it the
 * constraints inside CardRequest are ignored.
 */
record CreatePaymentRequest(
		@NotNull @Positive @Max(value = Payment.MAX_AMOUNT_PAISE,
				message = "must be at most 1,00,000 rupees (10000000 paise)") Long amountPaise,
		@NotBlank @Pattern(regexp = "[A-Z]{3}", message = "must be a 3-letter ISO 4217 code such as INR") String currency,
		@Size(max = 255) String description, @NotNull @Valid CardRequest card) {
}
