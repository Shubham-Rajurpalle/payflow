package com.payforge.payment;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import com.payforge.common.error.IllegalTransitionException;
import com.payforge.common.error.ValidationException;
import com.payforge.common.persistence.BaseEntity;
import com.payforge.merchant.Merchant;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * One attempt to move money from a customer to a merchant.
 *
 * This is a "rich" entity: it has getters but NO setters. The only way to change
 * the status is a verb such as {@link #markCaptured()}, and every verb goes through
 * {@link #transitionTo}, which checks the state machine and writes a history row.
 * Code elsewhere cannot put a payment into an impossible state even by mistake.
 */
@Entity
@Table(name = "payments")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Payment extends BaseEntity {

	private static final Pattern ISO_4217 = Pattern.compile("[A-Z]{3}");

	@ManyToOne(fetch = FetchType.LAZY, optional = false)
	@JoinColumn(name = "merchant_id", nullable = false, updatable = false)
	private Merchant merchant;

	// Money is a whole number of paise in a long. Never double: binary floating
	// point cannot represent 0.10 exactly, and rounding errors in money are bugs.
	@Column(name = "amount_paise", nullable = false, updatable = false)
	private long amountPaise;

	// The column is CHAR(3). Hibernate assumes a String is VARCHAR, and with
	// ddl-auto=validate that mismatch fails startup, so the JDBC type is stated.
	@JdbcTypeCode(SqlTypes.CHAR)
	@Column(nullable = false, updatable = false, length = 3)
	private String currency;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false, length = 32)
	private PaymentStatus status;

	@Column(length = 255)
	private String description;

	/** The bank's own reference for this payment; known once it is authorized. */
	@Column(name = "acquirer_ref", length = 100)
	private String acquirerRef;

	@Column(name = "failure_reason", length = 255)
	private String failureReason;

	// mappedBy: the foreign key lives in payment_status_history.payment_id; this
	//   side is only a read view of it.
	// cascade PERSIST: saving the payment also inserts any new history rows, in the
	//   same transaction. A status change without its history row cannot be committed.
	// OrderBy id: history ids are UUIDv7, so id order is the order they were written.
	// (LAZY is already the default for collections: the rows load on first access.)
	@OneToMany(mappedBy = "payment", cascade = CascadeType.PERSIST)
	@OrderBy("id ASC")
	private List<PaymentStatusHistory> history = new ArrayList<>();

	public Payment(Merchant merchant, long amountPaise, String currency, String description) {
		// The same rules exist as CHECK constraints in the database. Checking here
		// too gives a clear error before any SQL runs; the constraints stay as the
		// last line of defence against anything that bypasses this class.
		if (merchant == null) {
			throw new ValidationException("merchant is required");
		}
		if (amountPaise <= 0) {
			throw new ValidationException("amount must be greater than zero");
		}
		if (currency == null || !ISO_4217.matcher(currency).matches()) {
			throw new ValidationException("currency must be a 3-letter upper-case ISO 4217 code");
		}
		this.merchant = merchant;
		this.amountPaise = amountPaise;
		this.currency = currency;
		this.description = description;
		this.status = PaymentStatus.INITIATED;
		history.add(new PaymentStatusHistory(this, null, PaymentStatus.INITIATED, "created"));
	}

	// ---- The verbs. Each one is a single legal move in the state machine. ----

	public void markProcessing() {
		transitionTo(PaymentStatus.PROCESSING, null);
	}

	public void markAuthorized(String acquirerRef) {
		transitionTo(PaymentStatus.AUTHORIZED, null);
		this.acquirerRef = acquirerRef;
	}

	public void markCaptured() {
		transitionTo(PaymentStatus.CAPTURED, null);
	}

	public void markVoided() {
		transitionTo(PaymentStatus.VOIDED, null);
	}

	public void markRefundInitiated() {
		transitionTo(PaymentStatus.REFUND_INITIATED, null);
	}

	/**
	 * @param partial true if part of the captured amount is still with the merchant
	 *                after this refund. The amounts themselves are tracked from Phase 3.
	 */
	public void markRefunded(boolean partial) {
		transitionTo(partial ? PaymentStatus.PARTIALLY_REFUNDED : PaymentStatus.REFUNDED, null);
	}

	public void markFailed(String reason) {
		transitionTo(PaymentStatus.FAILED, reason);
		this.failureReason = reason;
	}

	// The single gate every status change passes through.
	private void transitionTo(PaymentStatus next, String reason) {
		if (!status.canTransitionTo(next)) {
			throw new IllegalTransitionException("Payment " + getId(), status.name(), next.name());
		}
		history.add(new PaymentStatusHistory(this, status, next, reason));
		this.status = next;
	}

	/** Read-only view: callers can look at the history but cannot add to or remove from it. */
	public List<PaymentStatusHistory> getHistory() {
		return Collections.unmodifiableList(history);
	}

}
