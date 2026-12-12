package com.payforge.payment;

import java.util.UUID;

import com.payforge.common.error.IllegalTransitionException;
import com.payforge.common.error.ValidationException;
import com.payforge.common.persistence.BaseEntity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * One attempt to return money for a payment. A payment can have several (partial
 * refunds), which is why the amounts live in their own table and not in a single
 * column on the payment.
 *
 * Like Payment it has no setters: a refund is created PENDING and ends exactly once,
 * as SUCCEEDED or FAILED.
 */
@Entity
@Table(name = "refunds")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Refund extends BaseEntity {

	@ManyToOne(fetch = FetchType.LAZY, optional = false)
	@JoinColumn(name = "payment_id", nullable = false, updatable = false)
	private Payment payment;

	// Copied from the payment so "this merchant's refunds" needs no join.
	@Column(name = "merchant_id", nullable = false, updatable = false)
	private UUID merchantId;

	@Column(name = "amount_paise", nullable = false, updatable = false)
	private long amountPaise;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false, length = 20)
	private RefundStatus status;

	/** Why the merchant refunded ("customer returned the item"). Free text, optional. */
	@Column(length = 255, updatable = false)
	private String reason;

	@Column(name = "acquirer_ref", length = 100)
	private String acquirerRef;

	@Column(name = "failure_reason", length = 255)
	private String failureReason;

	Refund(Payment payment, long amountPaise, String reason) {
		if (amountPaise <= 0) {
			throw new ValidationException("refund amount must be greater than zero");
		}
		this.payment = payment;
		this.merchantId = payment.getMerchant().getId();
		this.amountPaise = amountPaise;
		this.reason = reason;
		this.status = RefundStatus.PENDING;
	}

	void markSucceeded(String acquirerRef) {
		requirePending(RefundStatus.SUCCEEDED);
		this.status = RefundStatus.SUCCEEDED;
		this.acquirerRef = acquirerRef;
	}

	void markFailed(String failureReason) {
		requirePending(RefundStatus.FAILED);
		this.status = RefundStatus.FAILED;
		this.failureReason = failureReason;
	}

	// A finished refund never changes again. Without this check a late or duplicate
	// answer from the bank could add the same refund to the payment's total twice.
	private void requirePending(RefundStatus next) {
		if (status != RefundStatus.PENDING) {
			throw new IllegalTransitionException("Refund " + getId(), status.name(), next.name());
		}
	}

}
