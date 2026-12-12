package com.payforge.common.error;

/**
 * Something we depend on (the bank) could not be reached, and nothing was changed.
 * Maps to HTTP 503 with a Retry-After header: the client did nothing wrong and may
 * simply try again.
 */
public class UpstreamUnavailableException extends DomainException {

	public UpstreamUnavailableException(String code, String message) {
		super(code, message);
	}

}
