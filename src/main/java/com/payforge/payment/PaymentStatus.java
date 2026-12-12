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
 * INITIATED -> PROCESSING -> AUTHORIZED -> CAPTURE_PENDING -> CAPTURED -> SETTLED
 *     |            |             |                               |  \
 *     +------------+-------------+-> FAILED                      |   +-> REFUND_INITIATED -> REFUNDED
 *                                |                               |              |  ^
 *                                +-> VOID_PENDING -> VOIDED      |              v  |
 *                                                                |       PARTIALLY_REFUNDED -> SETTLED
 *                                                                v
 *                (CAPTURED, PARTIALLY_REFUNDED, REFUNDED, SETTLED) -> DISPUTED -> DISPUTE_WON / DISPUTE_LOST
 * </pre>
 *
 * REQUIRES_ACTION sits between INITIATED and PROCESSING for payments the fraud check wants verified: the
 * cardholder must pass a 3-D Secure challenge first (INITIATED -> REQUIRES_ACTION -> PROCESSING, or -> FAILED
 * when the challenge fails or expires). The bank has not been called yet in that state.
 *
 * Four states mean "a request is with the bank and we do not know the answer yet":
 * PROCESSING (authorize), CAPTURE_PENDING, VOID_PENDING and REFUND_INITIATED. Each
 * is saved and committed BEFORE the bank is called. If the call times out, or the
 * application crashes mid-call, the payment is still sitting in that state, which
 * says exactly which question has to be asked of the bank to find out what happened.
 */
public enum PaymentStatus {

	/** Created in our database; nothing sent to the bank yet. */
	INITIATED,
	/** Waiting for the cardholder to pass a 3-D Secure challenge. The bank has not been called. */
	REQUIRES_ACTION,
	/** Authorization request is with the bank. */
	PROCESSING,
	/** The bank reserved the money on the card. Nothing has moved yet. */
	AUTHORIZED,
	/** A capture request is with the bank. */
	CAPTURE_PENDING,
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
	/** A request to release the authorization is with the bank. */
	VOID_PENDING,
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
		allow(INITIATED, PROCESSING, REQUIRES_ACTION, FAILED);
		// The challenge passed (go to the bank), or failed / ran out of time.
		allow(REQUIRES_ACTION, PROCESSING, FAILED);
		allow(PROCESSING, AUTHORIZED, FAILED);
		// There is no direct AUTHORIZED -> CAPTURED: the pending state in between is
		// what makes "we asked the bank but never heard back" visible and recoverable.
		allow(AUTHORIZED, CAPTURE_PENDING, VOID_PENDING, FAILED);
		// The bank answers yes (forward) or refuses (back to AUTHORIZED, nothing changed).
		allow(CAPTURE_PENDING, CAPTURED, AUTHORIZED);
		allow(VOID_PENDING, VOIDED, AUTHORIZED);
		allow(CAPTURED, REFUND_INITIATED, SETTLED, DISPUTED);
		// A refund request can end three ways: everything is now refunded, part is
		// refunded, or the bank refused and nothing changed (back to CAPTURED). It
		// can NOT end in FAILED: the customer's money was captured, and FAILED would
		// claim that no money ever moved.
		allow(REFUND_INITIATED, REFUNDED, PARTIALLY_REFUNDED, CAPTURED, SETTLED);
		allow(PARTIALLY_REFUNDED, REFUND_INITIATED, SETTLED, DISPUTED);
		allow(REFUNDED, DISPUTED);
		// A settled payment can still be refunded (the next payout is reduced); a refused refund returns it to SETTLED.
		allow(SETTLED, REFUND_INITIATED, DISPUTED);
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

	/** True while a request is with the bank and its outcome is not known yet. */
	public boolean isAwaitingBank() {
		return this == PROCESSING || this == CAPTURE_PENDING || this == VOID_PENDING || this == REFUND_INITIATED;
	}

}
