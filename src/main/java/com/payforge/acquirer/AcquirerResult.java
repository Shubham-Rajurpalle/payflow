package com.payforge.acquirer;

/**
 * The bank's answer. "sealed" means these two records are the ONLY possible
 * implementations, and the compiler knows it: a {@code switch} over an AcquirerResult
 * must handle both, and adding a third kind later makes every such switch fail to
 * compile until it is handled. That is safer than a boolean "approved" flag with
 * fields that are null half of the time (what the reference guide used).
 */
public sealed interface AcquirerResult {

	/** @param acquirerRef the bank's own id for this operation */
	record Approved(String acquirerRef) implements AcquirerResult {
	}

	/**
	 * @param code a stable, machine-readable reason ("insufficient_funds")
	 * @param message the same for humans
	 */
	record Declined(String code, String message) implements AcquirerResult {
	}

}
