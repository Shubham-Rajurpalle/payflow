package com.payforge.payment;

import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.payforge.acquirer.AcquirerClient;
import com.payforge.acquirer.AcquirerResult;
import com.payforge.acquirer.AcquirerResult.Approved;
import com.payforge.acquirer.AcquirerResult.Declined;
import com.payforge.acquirer.AcquirerTimeoutException;
import com.payforge.acquirer.AcquirerUnavailableException;
import com.payforge.acquirer.AuthorizationRequest;
import com.payforge.acquirer.CardDetails;
import com.payforge.audit.Auditable;
import com.payforge.common.error.AcquirerDeclinedException;
import com.payforge.common.error.UpstreamUnavailableException;
import com.payforge.common.web.PageResponse;
import com.payforge.fraud.FraudService;
import com.payforge.fraud.RiskAssessment;
import com.payforge.payment.PaymentTransactions.BankStep;
import com.payforge.payment.PaymentTransactions.RefundStep;

import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * The payment module's public API, and the place where our database and the bank
 * are kept in step.
 *
 * Every operation that involves the bank has the same three-part shape:
 *
 * <pre>
 * 1. transaction: move the payment to a "pending" state and COMMIT
 * 2. no transaction: call the bank
 * 3. transaction: record what the bank answered and COMMIT
 * </pre>
 *
 * Why not one transaction around all three? A bank call takes anywhere from 100 ms to
 * many seconds. A transaction held open for that long keeps a database connection
 * (the pool has about ten) and a lock on the payment row for the whole time, so a
 * slow bank would stall the entire application. And if the bank had already taken the
 * money when our transaction then rolled back, our database would have no trace that
 * anything was ever sent.
 *
 * With step 1 committed first, whatever happens next (timeout, crash, restart) the
 * payment is sitting in a pending state that says exactly what was in flight.
 *
 * This class deliberately has NO @Transactional.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PaymentService {

	private final PaymentMetrics metrics;

	private final PaymentTransactions tx;

	private final AcquirerClient acquirer;

	private final FraudService fraud;

	// ---------- create + authorize ----------

	/** @param onCreated called with the payment's id as soon as it exists (used to link an idempotency key) */
	@Auditable(value = "PAYMENT_CREATE", resource = "payment", resourceId = "#result.id()",
			details = "#request.amountPaise() + ' ' + #request.currency()")
	PaymentResponse create(UUID merchantId, CreatePaymentRequest request, Consumer<UUID> onCreated) {
		PaymentResponse payment = doCreate(merchantId, request, onCreated);
		metrics.created(payment.status());
		return payment;
	}

	private PaymentResponse doCreate(UUID merchantId, CreatePaymentRequest request, Consumer<UUID> onCreated) {
		CardDetails card = request.card().toCardDetails();
		// The fraud check comes first and needs no transaction. The card number is used for the check only.
		RiskAssessment risk = fraud.assess(merchantId, request.amountPaise(), card.number());
		// Step 1 (committed): the payment exists whatever happens next.
		PaymentResponse payment = switch (risk.decision()) {
			case ALLOW -> tx.begin(merchantId, request.amountPaise(), request.currency(), request.description(), card, risk);
			case REVIEW -> tx.beginChallenged(merchantId, request.amountPaise(), request.currency(),
					request.description(), card, risk);
			case BLOCK -> tx.beginBlocked(merchantId, request.amountPaise(), request.currency(), request.description(),
					card, risk);
		};
		onCreated.accept(payment.id());
		if (payment.status() != PaymentStatus.PROCESSING) {
			// Blocked (FAILED) or waiting for the cardholder (REQUIRES_ACTION): the bank is not involved.
			return payment;
		}
		return authorizeAtBank(payment, card);
	}

	/**
	 * Steps 2 and 3 of authorizing: ask the bank (no transaction), then record the answer. Used by a new payment and
	 * by a payment whose 3-D Secure challenge just passed.
	 */
	private PaymentResponse authorizeAtBank(PaymentResponse payment, CardDetails card) {
		UUID id = payment.id();
		try {
			// Step 2.
			AcquirerResult result = callBank(() -> acquirer.authorize(
					new AuthorizationRequest(reference("auth", id), payment.amountPaise(), payment.currency(), card)));
			// Step 3. The switch must cover every kind of AcquirerResult: it is a sealed
			// interface, so the compiler checks that, and no "default" branch is needed.
			return switch (result) {
				case Approved approved -> tx.authorized(id, approved.acquirerRef());
				case Declined declined -> tx.failed(id, declined.code());
			};
		}
		catch (AcquirerTimeoutException ex) {
			// Unknown outcome: the bank may have reserved the money. Do NOT mark FAILED and
			// do NOT send it again. The payment stays PROCESSING until the bank is asked
			// what happened (the resolver job of Phase 9).
			log.warn("Authorization outcome unknown for payment {}: {}", id, ex.getMessage());
			return payment;
		}
		catch (AcquirerUnavailableException ex) {
			// The request never reached the bank: certain that nothing was reserved.
			log.warn("Bank unreachable while authorizing payment {}: {}", id, ex.getMessage());
			return tx.failed(id, "acquirer_unavailable");
		}
	}

	// ---------- 3-D Secure (called by the threeds module) ----------

	/** The cardholder passed the challenge: REQUIRES_ACTION -> PROCESSING, then the bank is asked. */
	public PaymentResponse resumeAfterChallenge(UUID paymentId, CardDetails card) {
		return authorizeAtBank(tx.resumeProcessing(paymentId), card);
	}

	/** The challenge failed or ran out of time: REQUIRES_ACTION -> FAILED. */
	public PaymentResponse failChallenge(UUID paymentId, String reason) {
		return tx.failed(paymentId, reason);
	}

	/** What the dispute module needs to know about the payment it is attaching a dispute to. */
	public record DisputedPayment(UUID merchantId, long amountPaise) {
	}

	/**
	 * A dispute was opened against this payment (called by the dispute module, inside its transaction).
	 *
	 * @throws com.payforge.common.error.IllegalTransitionException (409) when the payment cannot be disputed
	 */
	public DisputedPayment dispute(UUID paymentId) {
		return tx.disputed(paymentId);
	}

	/** The dispute ended: DISPUTE_WON (we keep the money) or DISPUTE_LOST (the bank takes it back). */
	public void resolveDispute(UUID paymentId, boolean won) {
		tx.disputeResolved(paymentId, won);
	}

	/**
	 * The bank paid this payment out (called by the settlement module).
	 *
	 * @return false when the payment cannot be settled in its current state (e.g. refunded in full)
	 */
	public boolean settle(UUID paymentId) {
		return tx.settled(paymentId);
	}

	public PaymentStatus statusOf(UUID paymentId) {
		return tx.statusOf(paymentId);
	}

	// ---------- capture ----------

	@Auditable(value = "PAYMENT_CAPTURE", resource = "payment", resourceId = "#paymentId")
	PaymentResponse capture(UUID merchantId, UUID paymentId) {
		Timer.Sample sample = metrics.startCapture();
		String outcome = "error";
		try {
			PaymentResponse response = doCapture(merchantId, paymentId);
			outcome = response.status() == PaymentStatus.CAPTURED ? "captured" : "pending";
			return response;
		}
		catch (AcquirerDeclinedException ex) {
			outcome = "declined";
			throw ex;
		}
		finally {
			metrics.captureFinished(sample, outcome);
		}
	}

	private PaymentResponse doCapture(UUID merchantId, UUID paymentId) {
		// Throws 404 (not this merchant's) or 409 (state does not allow it) before the bank is involved.
		BankStep step = tx.startCapture(merchantId, paymentId);
		try {
			AcquirerResult result = callBank(
					() -> acquirer.capture(reference("capture", paymentId), step.acquirerRef(), step.amountPaise()));
			return switch (result) {
				case Approved approved -> tx.captured(paymentId);
				case Declined declined -> {
					tx.captureRefused(paymentId, declined.code());
					throw new AcquirerDeclinedException(declined.code(), declined.message());
				}
			};
		}
		catch (AcquirerTimeoutException ex) {
			// The single most dangerous moment in a gateway: the customer may have been
			// charged. Retrying here could charge them twice; marking FAILED could hand
			// the merchant goods-shipped-but-"unpaid". So: stay CAPTURE_PENDING.
			log.warn("Capture outcome unknown for payment {}: {}", paymentId, ex.getMessage());
			return tx.get(merchantId, paymentId);
		}
		catch (AcquirerUnavailableException ex) {
			tx.captureRefused(paymentId, "acquirer_unavailable");
			throw bankUnreachable();
		}
	}

	// ---------- void ----------

	@Auditable(value = "PAYMENT_VOID", resource = "payment", resourceId = "#paymentId")
	PaymentResponse voidPayment(UUID merchantId, UUID paymentId) {
		BankStep step = tx.startVoid(merchantId, paymentId);
		try {
			AcquirerResult result = callBank(
					() -> acquirer.voidAuthorization(reference("void", paymentId), step.acquirerRef()));
			return switch (result) {
				case Approved approved -> tx.voided(paymentId);
				case Declined declined -> {
					tx.voidRefused(paymentId, declined.code());
					throw new AcquirerDeclinedException(declined.code(), declined.message());
				}
			};
		}
		catch (AcquirerTimeoutException ex) {
			log.warn("Void outcome unknown for payment {}: {}", paymentId, ex.getMessage());
			return tx.get(merchantId, paymentId);
		}
		catch (AcquirerUnavailableException ex) {
			tx.voidRefused(paymentId, "acquirer_unavailable");
			throw bankUnreachable();
		}
	}

	// ---------- refund ----------

	@Auditable(value = "PAYMENT_REFUND", resource = "payment", resourceId = "#paymentId",
			details = "#request.amountPaise() == null ? 'full refund' : #request.amountPaise() + ' paise'")
	RefundResponse refund(UUID merchantId, UUID paymentId, RefundRequest request) {
		RefundStep step = tx.startRefund(merchantId, paymentId, request.amountPaise(), request.reason());
		try {
			// The reference is the REFUND's id, not the payment's: a payment can have
			// several refunds, and each must be its own operation at the bank.
			AcquirerResult result = callBank(() -> acquirer.refund(reference("refund", step.refundId()),
					step.acquirerRef(), step.amountPaise()));
			return switch (result) {
				case Approved approved -> tx.refundSucceeded(step.refundId(), approved.acquirerRef());
				// A refused refund is a result, not an error: the refund exists, with status FAILED.
				case Declined declined -> tx.refundRefused(step.refundId(), declined.code());
			};
		}
		catch (AcquirerTimeoutException ex) {
			log.warn("Refund outcome unknown for refund {} of payment {}: {}", step.refundId(), paymentId,
					ex.getMessage());
			return tx.getRefund(step.refundId());
		}
		catch (AcquirerUnavailableException ex) {
			tx.refundRefused(step.refundId(), "acquirer_unavailable");
			throw bankUnreachable();
		}
	}

	// ---------- reads ----------

	public PaymentResponse get(UUID merchantId, UUID paymentId) {
		return tx.get(merchantId, paymentId);
	}

	PageResponse<PaymentResponse> list(UUID merchantId, PaymentStatus status, String cursor, int limit) {
		return tx.list(merchantId, status, cursor, limit);
	}

	List<PaymentEventResponse> history(UUID merchantId, UUID paymentId) {
		return tx.history(merchantId, paymentId);
	}

	List<RefundResponse> refundsOf(UUID merchantId, UUID paymentId) {
		return tx.refundsOf(merchantId, paymentId);
	}

	// ---------- helpers ----------

	/**
	 * The one door to the bank. It turns the rule "no bank call inside a transaction"
	 * from a comment into something that fails loudly: if a future change wraps one of
	 * these methods in a transaction, every test that touches it breaks at once.
	 */
	private static <T> T callBank(Supplier<T> call) {
		if (TransactionSynchronizationManager.isActualTransactionActive()) {
			throw new IllegalStateException("The acquirer must never be called inside a database transaction");
		}
		return call.get();
	}

	/** Our name for one operation at the bank, e.g. "capture:0195...". See AcquirerClient. */
	static String reference(String operation, UUID id) {
		return operation + ":" + id;
	}

	private static UpstreamUnavailableException bankUnreachable() {
		return new UpstreamUnavailableException("acquirer_unavailable",
				"The bank could not be reached. Nothing was changed; please try again.");
	}

}
