package com.payforge.acquirer;

/**
 * The bank could not be asked, or did not answer. This is NOT a DomainException:
 * it is a technical failure of a dependency, and the payment service decides what it
 * means for the payment (see the two subclasses).
 */
public abstract class AcquirerException extends RuntimeException {

	protected AcquirerException(String message) {
		super(message);
	}

}
