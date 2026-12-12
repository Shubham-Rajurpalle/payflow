package com.payforge.payment;

import org.hibernate.validator.constraints.LuhnCheck;

import com.payforge.acquirer.CardDetails;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

/**
 * The card part of "create payment".
 *
 * @LuhnCheck verifies the check digit every card number carries (the Luhn formula).
 * It catches typos before we spend a bank call on a number that cannot exist. It says
 * nothing about whether the card is real or has money: only the bank knows that.
 */
record CardRequest(@NotBlank @Pattern(regexp = "\\d{12,19}", message = "must be 12 to 19 digits") @LuhnCheck String number,
		@NotNull @Min(1) @Max(12) Integer expMonth, @NotNull @Min(2000) @Max(2100) Integer expYear,
		@NotBlank @Pattern(regexp = "\\d{3,4}", message = "must be 3 or 4 digits") String cvv) {

	CardDetails toCardDetails() {
		return new CardDetails(number, expMonth, expYear, cvv);
	}

	// Card data must never reach a log line, and a record prints all its fields by default.
	@Override
	public String toString() {
		return "CardRequest[****]";
	}

}
