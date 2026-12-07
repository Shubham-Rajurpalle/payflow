package com.payforge.common.error;

/**
 * A state change the state machine does not allow, for example capturing a payment
 * that has already been voided. Maps to HTTP 409 Conflict: the request itself is
 * well-formed, it just conflicts with the current state of the resource.
 *
 * A dedicated type (instead of the JDK's IllegalStateException) lets the error
 * handler turn exactly this into 409 without also catching unrelated bugs that
 * happen to throw IllegalStateException.
 */
public class IllegalTransitionException extends DomainException {

	// Kept as plain strings so this class in "common" does not depend on a feature package.
	private final String from;
	private final String to;

	public IllegalTransitionException(String what, String from, String to) {
		super("illegal_transition", "%s cannot go from %s to %s".formatted(what, from, to));
		this.from = from;
		this.to = to;
	}

	public String getFrom() {
		return from;
	}

	public String getTo() {
		return to;
	}

}
