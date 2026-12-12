package com.payforge.acquirer;

/**
 * The request never reached the bank (connection refused, DNS failure, circuit
 * breaker open). Nothing happened on the bank's side, so the operation definitely
 * did not take place and it is safe to try again later.
 */
public class AcquirerUnavailableException extends AcquirerException {

	public AcquirerUnavailableException(String message) {
		super(message);
	}

}
