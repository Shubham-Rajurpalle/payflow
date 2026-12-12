package com.payforge.common.error;

/** The input breaks a business rule (amount not positive, bad currency code, ...). Maps to HTTP 400/422. */
public class ValidationException extends DomainException {

	public ValidationException(String message) {
		super("validation_failed", message);
	}

	/** For a rule with its own stable code, so clients can tell it apart ("refund_exceeds_captured_amount"). */
	public ValidationException(String code, String message) {
		super(code, message);
	}

}
