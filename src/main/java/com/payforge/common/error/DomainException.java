package com.payforge.common.error;

/**
 * Root of every error PayForge raises on purpose. Each subclass stands for one
 * kind of business failure and (from Phase 3) maps to exactly one HTTP status.
 *
 * Unchecked (extends RuntimeException) for two reasons: callers are not forced to
 * catch errors they cannot handle, and Spring rolls a transaction back on unchecked
 * exceptions by default (it does NOT for checked ones).
 */
public abstract class DomainException extends RuntimeException {

	// A short, stable, machine-readable identifier ("illegal_transition"). Clients
	// branch on this; the human message may be reworded at any time.
	private final String code;

	protected DomainException(String code, String message) {
		super(message);
		this.code = code;
	}

	public String getCode() {
		return code;
	}

}
