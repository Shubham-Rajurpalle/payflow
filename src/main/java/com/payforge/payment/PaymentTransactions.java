package com.payforge.payment;

import java.util.List;
import java.util.UUID;

import org.springframework.data.domain.Limit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.payforge.common.error.NotFoundException;
import com.payforge.common.web.Cursor;
import com.payforge.common.web.PageResponse;
import com.payforge.merchant.MerchantService;
import com.payforge.outbox.OutboxService;

import lombok.RequiredArgsConstructor;

/**
 * Every database step of a payment, each one a short transaction of its own.
 *
 * Why is this a separate class from PaymentService? Two reasons.
 *
 * 1. @Transactional works through a PROXY: Spring wraps this bean, and the wrapper
 * opens and commits the transaction around each call that comes in from outside. A
 * method calling another method of its own class ("this.step()") never passes through
 * the wrapper, so the annotation would silently do nothing. PaymentService calling
 * this bean does pass through it.
 *
 * 2. It makes the rule "never call the bank inside a transaction" visible in the code:
 * PaymentService has no @Transactional anywhere; it calls a method here (commit), then
 * the bank, then another method here (commit).
 *
 * Package-private: other modules use PaymentService.
 */
@Service
@RequiredArgsConstructor
class PaymentTransactions {

	/** What the service needs to know to call the bank after a "start" step has committed. */
	record BankStep(UUID paymentId, String acquirerRef, long amountPaise) {
	}

	record RefundStep(UUID refundId, UUID paymentId, String acquirerRef, long amountPaise) {
	}

	private final PaymentRepository payments;

	private final RefundRepository refunds;

	private final MerchantService merchants;

	private final PaymentProperties properties;

	private final JdbcTemplate jdbc;

	private final OutboxService outbox;

	// ---------- authorize ----------

	/** INITIATED -> PROCESSING, committed. From here on the payment exists whatever the bank does. */
	@Transactional
	PaymentResponse begin(UUID merchantId, long amountPaise, String currency, String description, String cardBrand,
			String cardLast4) {
		Payment payment = new Payment(merchants.reference(merchantId), amountPaise, currency, description, cardBrand,
				cardLast4);
		payment.markProcessing();
		return PaymentResponse.from(payments.save(payment));
	}

	@Transactional
	PaymentResponse authorized(UUID paymentId, String acquirerRef) {
		Payment payment = loadForUpdate(paymentId);
		payment.markAuthorized(acquirerRef);
		return savedAndRecorded(payment, "payment.authorized");
	}

	@Transactional
	PaymentResponse failed(UUID paymentId, String reason) {
		Payment payment = loadForUpdate(paymentId);
		payment.markFailed(reason);
		return savedAndRecorded(payment, "payment.failed");
	}

	// ---------- capture ----------

	@Transactional
	BankStep startCapture(UUID merchantId, UUID paymentId) {
		Payment payment = loadOwnedForUpdate(merchantId, paymentId);
		payment.markCapturePending();
		return new BankStep(payment.getId(), payment.getAcquirerRef(), payment.getAmountPaise());
	}

	@Transactional
	PaymentResponse captured(UUID paymentId) {
		Payment payment = loadForUpdate(paymentId);
		payment.markCaptured();
		return savedAndRecorded(payment, "payment.captured");
	}

	@Transactional
	void captureRefused(UUID paymentId, String reason) {
		loadForUpdate(paymentId).markCaptureRefused(reason);
	}

	// ---------- void ----------

	@Transactional
	BankStep startVoid(UUID merchantId, UUID paymentId) {
		Payment payment = loadOwnedForUpdate(merchantId, paymentId);
		payment.markVoidPending();
		return new BankStep(payment.getId(), payment.getAcquirerRef(), payment.getAmountPaise());
	}

	@Transactional
	PaymentResponse voided(UUID paymentId) {
		Payment payment = loadForUpdate(paymentId);
		payment.markVoided();
		return savedAndRecorded(payment, "payment.voided");
	}

	@Transactional
	void voidRefused(UUID paymentId, String reason) {
		loadForUpdate(paymentId).markVoidRefused(reason);
	}

	// ---------- refund ----------

	/**
	 * CAPTURED or PARTIALLY_REFUNDED -> REFUND_INITIATED, plus a PENDING refund row, in
	 * one transaction: either both exist or neither does.
	 *
	 * @param requestedPaise null means "everything that is left"
	 */
	@Transactional
	RefundStep startRefund(UUID merchantId, UUID paymentId, Long requestedPaise, String reason) {
		Payment payment = loadOwnedForUpdate(merchantId, paymentId);
		long amount = requestedPaise != null ? requestedPaise : payment.refundableAmountPaise();
		// Throws if the state does not allow a refund or the amount is more than what is left.
		payment.markRefundInitiated(amount);
		Refund refund = refunds.save(new Refund(payment, amount, reason));
		return new RefundStep(refund.getId(), payment.getId(), payment.getAcquirerRef(), amount);
	}

	@Transactional
	RefundResponse refundSucceeded(UUID refundId, String acquirerRef) {
		Refund refund = loadRefund(refundId);
		// Lock the PAYMENT first: its running total is the shared thing being changed.
		Payment payment = loadForUpdate(refund.getPayment().getId());
		refund.markSucceeded(acquirerRef);
		// The refund row and the payment's running total change together or not at all.
		payment.applyRefund(refund.getAmountPaise());
		return savedAndRecorded(refund, payment, "refund.succeeded");
	}

	@Transactional
	RefundResponse refundRefused(UUID refundId, String reason) {
		Refund refund = loadRefund(refundId);
		Payment payment = loadForUpdate(refund.getPayment().getId());
		refund.markFailed(reason);
		payment.markRefundRefused(reason);
		return savedAndRecorded(refund, payment, "refund.failed");
	}

	// ---------- resolver ----------

	/** What the resolver must ask the bank about: one entry per operation whose outcome is still unknown. */
	record Unresolved(UUID paymentId, PaymentStatus status, UUID refundId) {
	}

	@Transactional(readOnly = true)
	List<Unresolved> unresolved(java.time.Instant olderThan, int limit) {
		List<Unresolved> result = new java.util.ArrayList<>();
		payments.findByStatusInAndUpdatedAtBefore(
				List.of(PaymentStatus.PROCESSING, PaymentStatus.CAPTURE_PENDING, PaymentStatus.VOID_PENDING), olderThan,
				Limit.of(limit))
			.forEach(p -> result.add(new Unresolved(p.getId(), p.getStatus(), null)));
		refunds.findByStatusAndUpdatedAtBefore(RefundStatus.PENDING, olderThan, Limit.of(limit))
			.forEach(r -> result.add(new Unresolved(r.getPayment().getId(), PaymentStatus.REFUND_INITIATED, r.getId())));
		return result;
	}

	// ---------- reads ----------

	@Transactional(readOnly = true)
	PaymentResponse get(UUID merchantId, UUID paymentId) {
		return PaymentResponse.from(loadOwned(merchantId, paymentId));
	}

	@Transactional(readOnly = true)
	RefundResponse getRefund(UUID refundId) {
		return RefundResponse.from(loadRefund(refundId));
	}

	@Transactional(readOnly = true)
	PageResponse<PaymentResponse> list(UUID merchantId, PaymentStatus status, String cursor, int limit) {
		// Ask for one row more than the page size: if it comes back, there is a next
		// page. That answers "hasMore" without a second COUNT query.
		Limit oneExtra = Limit.of(limit + 1);
		UUID before = Cursor.decode(cursor);
		List<Payment> rows = status == null
				? payments.findByMerchantIdAndIdLessThanOrderByIdDesc(merchantId, before, oneExtra)
				: payments.findByMerchantIdAndStatusAndIdLessThanOrderByIdDesc(merchantId, status, before, oneExtra);
		boolean hasMore = rows.size() > limit;
		List<Payment> page = hasMore ? rows.subList(0, limit) : rows;
		String nextCursor = hasMore ? Cursor.encode(page.get(page.size() - 1).getId()) : null;
		return new PageResponse<>(page.stream().map(PaymentResponse::from).toList(), nextCursor, hasMore);
	}

	@Transactional(readOnly = true)
	List<PaymentEventResponse> history(UUID merchantId, UUID paymentId) {
		// The lazy history collection is read here, while the transaction (and so the
		// Hibernate session) is still open. Reading it in the controller would fail
		// with LazyInitializationException, because open-in-view is off.
		return loadOwned(merchantId, paymentId).getHistory().stream().map(PaymentEventResponse::from).toList();
	}

	@Transactional(readOnly = true)
	List<RefundResponse> refundsOf(UUID merchantId, UUID paymentId) {
		loadOwned(merchantId, paymentId);
		return refunds.findByPaymentIdAndMerchantIdOrderByIdAsc(paymentId, merchantId)
			.stream()
			.map(RefundResponse::from)
			.toList();
	}

	// ---------- helpers ----------

	// Scoped by merchant: used by every step that starts from an id the CLIENT sent.
	private Payment loadOwned(UUID merchantId, UUID paymentId) {
		return payments.findByIdAndMerchantId(paymentId, merchantId).orElseThrow(() -> new NotFoundException("Payment"));
	}

	// Locking variants, for every step that changes a payment. The lock is held until this
	// transaction ends, which is only a few statements: the bank is never called while it is held.
	private Payment loadOwnedForUpdate(UUID merchantId, UUID paymentId) {
		limitLockWait();
		return payments.findByIdAndMerchantIdForUpdate(paymentId, merchantId)
			.orElseThrow(() -> new NotFoundException("Payment"));
	}

	// By id only: used by the "after the bank answered" steps, whose id comes from our own earlier step.
	private Payment loadForUpdate(UUID paymentId) {
		limitLockWait();
		return payments.findByIdForUpdate(paymentId).orElseThrow(() -> new NotFoundException("Payment"));
	}

	/**
	 * Hibernate's PostgreSQL dialect cannot put a timeout into "FOR UPDATE" (only NOWAIT
	 * or SKIP LOCKED), so we set PostgreSQL's own lock_timeout for this transaction.
	 * SET LOCAL lasts until commit/rollback and cannot leak to the next user of the pooled
	 * connection. The value is a number from configuration, never user input.
	 */
	private void limitLockWait() {
		jdbc.execute("SET LOCAL lock_timeout = " + properties.lockTimeout().toMillis());
	}

	private Refund loadRefund(UUID refundId) {
		return refunds.findById(refundId).orElseThrow(() -> new NotFoundException("Refund"));
	}

	/**
	 * The payment was loaded in this transaction, so it is "managed": Hibernate already
	 * tracks it and will write the changes by itself. There is deliberately no save()
	 * here. save() on an entity that has a version calls EntityManager.merge(), which is
	 * meant for objects that came from OUTSIDE the session; used on a managed payment
	 * with a brand-new history row, it tried to insert an empty copy of that row.
	 *
	 * flush() only says "send the pending SQL now" (instead of at commit), so that the
	 * response carries the updatedAt the auditing listener sets while flushing.
	 */
	private PaymentResponse saved(Payment payment) {
		payments.flush();
		return PaymentResponse.from(payment);
	}

	private RefundResponse saved(Refund refund) {
		refunds.flush();
		return RefundResponse.from(refund);
	}

	/**
	 * Saves the change AND writes its event, in the transaction that is running. Both commit or
	 * neither does: there is no "captured but no event" and no "event but not captured". The event
	 * data is the same JSON the API returns, so what a webhook says is what GET /payments/{id} says.
	 */
	private PaymentResponse savedAndRecorded(Payment payment, String eventType) {
		PaymentResponse response = saved(payment);
		outbox.record(payment.getMerchant().getId(), "payment", payment.getId(), eventType,
				new PaymentEventData(response, null));
		return response;
	}

	private RefundResponse savedAndRecorded(Refund refund, Payment payment, String eventType) {
		RefundResponse response = saved(refund);
		payments.flush();
		outbox.record(payment.getMerchant().getId(), "payment", payment.getId(), eventType,
				new PaymentEventData(PaymentResponse.from(payment), response));
		return response;
	}

}
