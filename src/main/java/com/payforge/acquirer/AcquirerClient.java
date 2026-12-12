package com.payforge.acquirer;

import java.util.Optional;

/**
 * Our view of the bank ("acquirer"): the company that actually talks to the card
 * networks and moves the money. PayForge never moves money itself; it asks the
 * acquirer to, and records what the acquirer answered.
 *
 * An interface, because there will be several implementations: the fake one used in
 * dev and tests, a decorator adding timeouts and a circuit breaker (Phase 9), and in
 * a real product one class per bank.
 *
 * <h2>The three possible outcomes of every call</h2>
 * <ol>
 * <li>It returns an {@link AcquirerResult}: the bank answered, approved or declined.</li>
 * <li>It throws {@link AcquirerUnavailableException}: the request never reached the
 * bank. Nothing happened; trying again is safe.</li>
 * <li>It throws {@link AcquirerTimeoutException}: the request was sent and no answer
 * came back. <b>The outcome is unknown</b>: the bank may have done it. The caller
 * must NOT simply send it again and must NOT assume failure; it asks
 * {@link #status(String)} later.</li>
 * </ol>
 *
 * <h2>The reference</h2>
 * Every operation carries a {@code reference} chosen by us (for example
 * "capture:&lt;payment id&gt;"). It is the bank-side idempotency key: the bank performs
 * an operation with a given reference at most once, and {@code status(reference)}
 * tells us what happened to it. It works even when an authorization timed out and we
 * never received the bank's own id for the payment.
 *
 * <b>Never call these methods inside a database transaction</b>: a bank call can take
 * seconds, and an open transaction holds a connection and row locks for all of it.
 */
public interface AcquirerClient {

	/** Reserve the amount on the card. Money does not move yet. */
	AcquirerResult authorize(AuthorizationRequest request);

	/** Take the reserved money. */
	AcquirerResult capture(String reference, String acquirerRef, long amountPaise);

	/** Release the reservation without taking anything. */
	AcquirerResult voidAuthorization(String reference, String acquirerRef);

	/** Return captured money to the cardholder. */
	AcquirerResult refund(String reference, String acquirerRef, long amountPaise);

	/**
	 * What happened to the operation we sent with this reference?
	 *
	 * @return the bank's answer, or empty if the bank never received such an operation
	 */
	Optional<AcquirerResult> status(String reference);

}
