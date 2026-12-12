package com.payforge.acquirer;

/**
 * The request was sent and no answer arrived in time. The outcome is UNKNOWN: the
 * bank may have processed it, and only the answer got lost.
 *
 * So this must never be treated as a failure, and the request must never be blindly
 * sent again (a second capture would charge the customer twice). The payment stays in
 * its pending state until {@link AcquirerClient#status(String)} says what happened.
 */
public class AcquirerTimeoutException extends AcquirerException {

	public AcquirerTimeoutException(String message) {
		super(message);
	}

}
