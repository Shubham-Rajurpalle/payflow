package com.payforge.payment;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Every state a payment can be in, plus the table of legal moves between them.
 * The table IS the state machine: to change the rules you change one line here.
 *
 * <pre>
 * INITIATED -> PROCESSING -> AUTHORIZED -> CAPTURED -> SETTLED
 *     |            |             |            |  \
 *     +------------+-------------+-> FAILED   |   +-> REFUND_INITIATED -> REFUNDED
 *                                |            |              |  ^
 *                                +-> VOIDED   |              v  |
 *                                             |       PARTIALLY_REFUNDED -> SETTLED
 *                                             v
 *                (CAPTURED, PARTIALLY_REFUNDED, REFUNDED, SETTLED) -> DISPUTED -> DISPUTE_WON / DISPUTE_LOST
 * </pre>
 */
public enum PaymentStatus {

	/** Created in our database; nothing sent to the bank yet. */
	INITIATED,
	/** Authorization request is with the bank. */
	PROCESSING,
	/** The bank reserved the money on the card. Nothing has moved yet. */
	AUTHORIZED,
	/** The reserved money was taken. */
	CAPTURED,
	/** A refund request is with the bank. */
	REFUND_INITIATED,
	/** Some, but not all, of the captured amount was returned. */
	PARTIALLY_REFUNDED,
	/** The whole captured amount was returned. */
	REFUNDED,
	/** The bank paid the money out to the merchant. */
	SETTLED,
	/** The authorization was released before capture. No money moved. */
	VOIDED,
	/** Declined or errored before capture. No money moved. */
	FAILED,
	/** The cardholder challenged the charge with their bank (a chargeback). */
	DISPUTED,
	DISPUTE_WON,
	DISPUTE_LOST;

	// Why a static map and not a constructor argument like CAPTURED(SETTLED, ...)?
	// Enum constants are created one after another, top to bottom. While CAPTURED is
	// being constructed, SETTLED does not exist yet, so it cannot be passed in. A
	// static block runs after ALL constants exist.
	// EnumMap / EnumSet are the collections made for enum keys: arrays and bit masks
	// underneath, so faster and smaller than HashMap / HashSet.
	private static final Map<PaymentStatus, Set<PaymentStatus>> ALLOWED = new EnumMap<>(PaymentStatus.class);

	static {
		allow(INITIATED, PROCESSING, FAILED);
		allow(PROCESSING, AUTHORIZED, FAILED);
		allow(AUTHORIZED, CAPTURED, VOIDED, FAILED);
		allow(CAPTURED, REFUND_INITIATED, SETTLED, DISPUTED);
		// A refund request can end three ways: everything is now refunded, part is
		// refunded, or the bank refused and nothing changed (back to CAPTURED). It
		// can NOT end in FAILED: the customer's money was captured, and FAILED would
		// claim that no money ever moved.
		allow(REFUND_INITIATED, REFUNDED, PARTIALLY_REFUNDED, CAPTURED);
		allow(PARTIALLY_REFUNDED, REFUND_INITIATED, SETTLED, DISPUTED);
		allow(REFUNDED, DISPUTED);
		allow(SETTLED, DISPUTED);
		allow(DISPUTED, DISPUTE_WON, DISPUTE_LOST);
		// Terminal states: nothing may follow.
		allow(VOIDED);
		allow(FAILED);
		allow(DISPUTE_WON);
		allow(DISPUTE_LOST);

		// Fail at startup, not in production, if someone adds a status above and
		// forgets to give it a row in this table.
		for (PaymentStatus status : values()) {
			if (!ALLOWED.containsKey(status)) {
				throw new IllegalStateException("No transition rule defined for " + status);
			}
		}
	}

	private static void allow(PaymentStatus from, PaymentStatus... targets) {
		Set<PaymentStatus> set = EnumSet.noneOf(PaymentStatus.class);
		Collections.addAll(set, targets);
		ALLOWED.put(from, Collections.unmodifiableSet(set));
	}

	public boolean canTransitionTo(PaymentStatus target) {
		return ALLOWED.get(this).contains(target);
	}

	/** The states that may follow this one. Read-only. */
	public Set<PaymentStatus> allowedTransitions() {
		return ALLOWED.get(this);
	}

	public boolean isTerminal() {
		return ALLOWED.get(this).isEmpty();
	}

}
