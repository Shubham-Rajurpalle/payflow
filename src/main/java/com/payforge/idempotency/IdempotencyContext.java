package com.payforge.idempotency;

import java.util.UUID;

/** Handed to the action so it can tell us which resource it is working on. */
public interface IdempotencyContext {

	/**
	 * "This request is about this payment." Stored on the key, so that if the process
	 * dies mid-request the recovery job can look at the payment's real state.
	 */
	void bindResource(UUID resourceId);

}
