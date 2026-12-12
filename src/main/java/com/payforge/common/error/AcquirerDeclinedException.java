package com.payforge.common.error;

/**
 * The bank answered, and the answer was no (a capture or void it refused). The
 * request was fine and our state allowed it; the bank did not. Maps to HTTP 422.
 */
public class AcquirerDeclinedException extends DomainException {

	public AcquirerDeclinedException(String code, String message) {
		super(code, message);
	}

}
