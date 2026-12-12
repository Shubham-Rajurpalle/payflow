package com.payforge.common.error;

/** The same request with this key is still running. Maps to HTTP 409 with Retry-After. */
public class IdempotencyInProgressException extends DomainException {

	public IdempotencyInProgressException() {
		super("idempotency_in_progress", "A request with this Idempotency-Key is still being processed.");
	}

}
