package com.payforge.threeds;

import java.util.UUID;

import org.springframework.stereotype.Service;

import com.payforge.acquirer.CardDetails;
import com.payforge.common.error.IllegalTransitionException;
import com.payforge.payment.PaymentResponse;
import com.payforge.payment.PaymentService;
import com.payforge.payment.PaymentStatus;
import com.payforge.threeds.ThreeDsService.Attempt;
import com.payforge.threeds.ThreeDsService.Unsettled;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Connects the two modules: a challenge ending becomes a payment change.
 *
 * Why a class of its own? The payment module opens challenges (so it depends on {@link ThreeDsService}); if
 * {@code ThreeDsService} also called the payment module the two would depend on each other in a circle. The
 * coordinator sits above both and the dependencies all point one way.
 *
 * NOT transactional: resuming a payment calls the bank, and no database transaction may be open around that call.
 * The order is "end the challenge (committed) -> change the payment (committed) -> mark settled (committed)".
 * A crash between two steps leaves a challenge that ended but is not settled, which {@link #reconcile()} finds
 * and finishes; every payment step is safe to repeat (it refuses a second move with IllegalTransitionException).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ChallengeCoordinator {

	/** What the customer's page learns after submitting a code. */
	public record Completion(String status, int attemptsLeft, PaymentStatus paymentStatus) {
	}

	private final ThreeDsService sessions;

	private final PaymentService payments;

	public Completion complete(String token, String code) {
		return switch (sessions.attempt(token, code)) {
			case Attempt.Wrong wrong -> new Completion("PENDING", wrong.attemptsLeft(), PaymentStatus.REQUIRES_ACTION);
			case Attempt.Verified ok -> new Completion("VERIFIED", 0, resume(ok.sessionId(), ok.paymentId(), ok.card()));
			case Attempt.TooManyAttempts failed -> new Completion("FAILED", 0, fail(failed.sessionId(), failed.paymentId(), "3ds_failed"));
			case Attempt.Expired expired -> new Completion("EXPIRED", 0, fail(expired.sessionId(), expired.paymentId(), "3ds_expired"));
		};
	}

	/**
	 * The safety net, run by a scheduler: expires old challenges and applies any ending that was not applied yet.
	 *
	 * @return how many challenges were settled in this run
	 */
	public int reconcile() {
		int settled = 0;
		for (Unsettled expired : sessions.expireDue()) {
			fail(expired.sessionId(), expired.paymentId(), "3ds_expired");
			settled++;
		}
		for (Unsettled u : sessions.unsettled()) {
			if ("VERIFIED".equals(u.status())) {
				resume(u.sessionId(), u.paymentId(), u.card());
			}
			else {
				fail(u.sessionId(), u.paymentId(), "EXPIRED".equals(u.status()) ? "3ds_expired" : "3ds_failed");
			}
			settled++;
		}
		return settled;
	}

	private PaymentStatus resume(UUID sessionId, UUID paymentId, CardDetails card) {
		PaymentStatus status;
		try {
			PaymentResponse payment = payments.resumeAfterChallenge(paymentId, card);
			status = payment.status();
		}
		catch (IllegalTransitionException ex) {
			// Already resumed by the other path (request vs safety net): nothing more to do.
			log.debug("Payment {} was already resumed", paymentId);
			status = payments.statusOf(paymentId);
		}
		sessions.markSettled(sessionId);
		return status;
	}

	private PaymentStatus fail(UUID sessionId, UUID paymentId, String reason) {
		PaymentStatus status;
		try {
			status = payments.failChallenge(paymentId, reason).status();
		}
		catch (IllegalTransitionException ex) {
			status = payments.statusOf(paymentId);
		}
		sessions.markSettled(sessionId);
		return status;
	}

}
