package com.payforge.payment;

public enum RefundStatus {

	/** The request is with the bank; the answer is not known yet. */
	PENDING,
	/** The bank returned the money. */
	SUCCEEDED,
	/** The bank refused. No money moved. */
	FAILED

}
