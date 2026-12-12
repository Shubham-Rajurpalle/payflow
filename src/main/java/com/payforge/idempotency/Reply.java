package com.payforge.idempotency;

/**
 * What an idempotent action produced, in a form that can be stored and replayed:
 * the HTTP status, the body object, and the Location header if any.
 */
public record Reply(int status, Object body, String location) {

	public Reply(int status, Object body) {
		this(status, body, null);
	}

}
