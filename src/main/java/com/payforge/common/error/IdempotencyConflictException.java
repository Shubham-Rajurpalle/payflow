package com.payforge.common.error;

/** The Idempotency-Key was already used for a DIFFERENT request. Maps to HTTP 422. */
public class IdempotencyConflictException extends DomainException {

	public IdempotencyConflictException() {
		super("idempotency_key_reused",
				"This Idempotency-Key was already used with a different request. Use a new key for a new request.");
	}

}
