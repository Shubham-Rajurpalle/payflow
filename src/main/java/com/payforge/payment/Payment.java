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

	/**
	 * The most one payment may be: 1,00,000 rupees. Written as rupees x 100 so the
	 * number of zeros can be checked by eye; a bare 10000000 is one typo away from
	 * being ten times too small or too large. A compile-time constant, so the same
	 * value is used by the @Max on the request DTO.
	 */
	public static final long MAX_AMOUNT_PAISE = 1_00_000L * 100;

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

	/** Total of all successful refunds. Never more than amountPaise (also a CHECK constraint). */
	@Column(name = "amount_refunded_paise", nullable = false)
	private long amountRefundedPaise;

	// All we keep of the card. The full number and CVV pass through memory on their
	// way to the bank and are never written anywhere.
	@Column(name = "card_brand", length = 20)
	private String cardBrand;

	@Column(name = "card_last4", length = 4)
	private String cardLast4;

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
		this(merchant, amountPaise, currency, description, null, null);
	}

	public Payment(Merchant merchant, long amountPaise, String currency, String description, String cardBrand,
			String cardLast4) {
		// The same rules exist as CHECK constraints in the database. Checking here
		// too gives a clear error before any SQL runs; the constraints stay as the
		// last line of defence against anything that bypasses this class.
		if (merchant == null) {
			throw new ValidationException("merchant is required");
		}
		if (amountPaise <= 0) {
			throw new ValidationException("amount must be greater than zero");
		}
		if (amountPaise > MAX_AMOUNT_PAISE) {
			throw new ValidationException("amount must be at most " + MAX_AMOUNT_PAISE + " paise");
		}
		if (currency == null || !ISO_4217.matcher(currency).matches()) {
			throw new ValidationException("currency must be a 3-letter upper-case ISO 4217 code");
		}
		this.merchant = merchant;
		this.amountPaise = amountPaise;
		this.currency = currency;
		this.description = description;
		this.cardBrand = cardBrand;
		this.cardLast4 = cardLast4;
		this.status = PaymentStatus.INITIATED;
		history.add(new PaymentStatusHistory(this, null, PaymentStatus.INITIATED, "created"));
	}

	// ---- The verbs. Each one is a single legal move in the state machine. ----

	/** The fraud check wants the cardholder verified before the bank is asked (3-D Secure). */
	public void markRequiresAction() {
		transitionTo(PaymentStatus.REQUIRES_ACTION, "3ds_required");
	}

	public void markProcessing() {
		transitionTo(PaymentStatus.PROCESSING, null);
	}

	public void markAuthorized(String acquirerRef) {
		transitionTo(PaymentStatus.AUTHORIZED, null);
		this.acquirerRef = acquirerRef;
	}

	/** "We are about to ask the bank to take the money." Committed before the call is made. */
	public void markCapturePending() {
		transitionTo(PaymentStatus.CAPTURE_PENDING, null);
	}

	public void markCaptured() {
		transitionTo(PaymentStatus.CAPTURED, null);
	}

	/** The bank said no to the capture. The authorization is untouched, so we are back at AUTHORIZED. */
	public void markCaptureRefused(String reason) {
		transitionTo(PaymentStatus.AUTHORIZED, reason);
	}

	public void markVoidPending() {
		transitionTo(PaymentStatus.VOID_PENDING, null);
	}

	public void markVoided() {
		transitionTo(PaymentStatus.VOIDED, null);
	}

	public void markVoidRefused(String reason) {
		transitionTo(PaymentStatus.AUTHORIZED, reason);
	}

	/** How much of the captured money has not been refunded yet. */
	public long refundableAmountPaise() {
		return amountPaise - amountRefundedPaise;
	}

	/**
	 * "We are about to ask the bank to return this much." The amount is checked here,
	 * inside the entity, so no caller can start a refund for more than is left.
	 */
	public void markRefundInitiated(long refundPaise) {
		// Check the state first: "this payment cannot be refunded (any more)" is a more
		// useful answer than a complaint about the amount.
		if (!status.canTransitionTo(PaymentStatus.REFUND_INITIATED)) {
			throw new IllegalTransitionException("Payment " + getId(), status.name(),
					PaymentStatus.REFUND_INITIATED.name());
		}
		if (refundPaise <= 0) {
			throw new ValidationException("refund amount must be greater than zero");
		}
		if (refundPaise > refundableAmountPaise()) {
			throw new ValidationException("refund_exceeds_captured_amount",
					"refund of %d paise is more than the %d paise still refundable".formatted(refundPaise,
							refundableAmountPaise()));
		}
		transitionTo(PaymentStatus.REFUND_INITIATED, null);
	}

	/** The bank confirmed a refund: add it to the total and move to REFUNDED or PARTIALLY_REFUNDED. */
	public void applyRefund(long refundPaise) {
		if (refundPaise <= 0 || refundPaise > refundableAmountPaise()) {
			throw new ValidationException("refund_exceeds_captured_amount",
					"refund of %d paise is more than the %d paise still refundable".formatted(refundPaise,
							refundableAmountPaise()));
		}
		boolean everythingReturned = refundPaise == refundableAmountPaise();
		transitionTo(everythingReturned ? PaymentStatus.REFUNDED : PaymentStatus.PARTIALLY_REFUNDED, null);
		this.amountRefundedPaise += refundPaise;
	}

	/** The bank refused the refund: nothing changed, so go back to where the payment was before. */
	public void markRefundRefused(String reason) {
		transitionTo(statusBeforeRefund(), reason);
	}

	/** The payout arrived and matched: CAPTURED or PARTIALLY_REFUNDED -> SETTLED. @return false if the state does not allow it */
	public boolean markSettledIfPossible() {
		if (!status.canTransitionTo(PaymentStatus.SETTLED)) {
			return false;
		}
		transitionTo(PaymentStatus.SETTLED, "payout_matched");
		return true;
	}

	// Where the payment was when this refund started: CAPTURED, PARTIALLY_REFUNDED or SETTLED. The history knows.
	private PaymentStatus statusBeforeRefund() {
		for (int i = history.size() - 1; i >= 0; i--) {
			PaymentStatusHistory entry = history.get(i);
			if (entry.getToStatus() == PaymentStatus.REFUND_INITIATED) {
				return entry.getFromStatus();
			}
		}
		return amountRefundedPaise == 0 ? PaymentStatus.CAPTURED : PaymentStatus.PARTIALLY_REFUNDED;
	}

	/** The cardholder's bank is taking the money back: from any paid state to DISPUTED. */
	public void markDisputed() {
		transitionTo(PaymentStatus.DISPUTED, "dispute_opened");
	}

	/** The dispute was decided: true = we keep the money, false = it is taken back. */
	public void markDisputeResolved(boolean won) {
		transitionTo(won ? PaymentStatus.DISPUTE_WON : PaymentStatus.DISPUTE_LOST, won ? "dispute_won" : "dispute_lost");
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
