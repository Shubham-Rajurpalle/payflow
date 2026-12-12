package com.payforge.payment;

import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.payforge.acquirer.AcquirerClient;
import com.payforge.acquirer.AcquirerException;
import com.payforge.acquirer.AcquirerResult;
import com.payforge.acquirer.AcquirerResult.Approved;
import com.payforge.acquirer.AcquirerResult.Declined;
import com.payforge.common.error.IllegalTransitionException;
import com.payforge.payment.PaymentTransactions.Unresolved;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Settles operations whose outcome was UNKNOWN (the bank did not answer in time).
 *
 * Such a payment sits in PROCESSING, CAPTURE_PENDING, VOID_PENDING (or has a PENDING refund). This job
 * asks the bank what happened to that exact reference and records the answer. It NEVER sends the operation
 * again: asking is read-only, re-sending might charge twice.
 *
 * <pre>
 * bank says Approved   -> the operation happened      -> record the success
 * bank says Declined   -> the bank said no            -> record the refusal (payment goes back)
 * bank has no record   -> the request never arrived   -> safe to treat as "did not happen"
 * bank cannot be asked -> leave it, try again next run
 * </pre>
 *
 * Safe to run on several instances at once: each settling step takes the payment's row lock and checks the
 * payment is still in the pending state; whoever comes second gets IllegalTransitionException and skips.
 * No transaction is open while the bank is asked.
 */
@Component
@RequiredArgsConstructor
@Slf4j
class PendingResolver {

	private final PaymentTransactions tx;

	private final AcquirerClient acquirer;

	private final PaymentProperties properties;

	private final Clock clock;

	int resolveStuck() {
		return resolveStuck(properties.pendingAfter());
	}

	/** @return how many operations were settled in this run */
	int resolveStuck(Duration olderThan) {
		int settled = 0;
		for (Unresolved item : tx.unresolved(clock.instant().minus(olderThan), 100)) {
			try {
				if (resolve(item)) {
					settled++;
				}
			}
			catch (IllegalTransitionException ex) {
				log.debug("Payment {} was settled by someone else meanwhile", item.paymentId());
			}
			catch (AcquirerException ex) {
				log.warn("Cannot ask the bank about payment {} yet: {}", item.paymentId(), ex.getMessage());
			}
		}
		return settled;
	}

	private boolean resolve(Unresolved item) {
		UUID id = item.paymentId();
		switch (item.status()) {
			case PROCESSING -> {
				Optional<AcquirerResult> answer = acquirer.status(PaymentService.reference("auth", id));
				if (answer.isEmpty()) {
					tx.failed(id, "no_response_from_bank");
				}
				else {
					switch (answer.get()) {
						case Approved a -> tx.authorized(id, a.acquirerRef());
						case Declined d -> tx.failed(id, d.code());
					}
				}
			}
			case CAPTURE_PENDING -> {
				Optional<AcquirerResult> answer = acquirer.status(PaymentService.reference("capture", id));
				if (answer.isPresent() && answer.get() instanceof Approved) {
					tx.captured(id);
				}
				else {
					tx.captureRefused(id, answer.map(r -> ((Declined) r).code()).orElse("not_received_by_bank"));
				}
			}
			case VOID_PENDING -> {
				Optional<AcquirerResult> answer = acquirer.status(PaymentService.reference("void", id));
				if (answer.isPresent() && answer.get() instanceof Approved) {
					tx.voided(id);
				}
				else {
					tx.voidRefused(id, answer.map(r -> ((Declined) r).code()).orElse("not_received_by_bank"));
				}
			}
			case REFUND_INITIATED -> {
				UUID refundId = item.refundId();
				Optional<AcquirerResult> answer = acquirer.status(PaymentService.reference("refund", refundId));
				if (answer.isPresent() && answer.get() instanceof Approved a) {
					tx.refundSucceeded(refundId, a.acquirerRef());
				}
				else {
					tx.refundRefused(refundId, answer.map(r -> ((Declined) r).code()).orElse("not_received_by_bank"));
				}
			}
			default -> {
				return false;
			}
		}
		return true;
	}

}
