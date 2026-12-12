package com.payforge.payment;

import java.util.List;

import com.payforge.merchant.Merchant;

/**
 * Builds payments for tests. There is no setStatus(), so a payment in a given
 * state is produced the only way production code can produce it: by walking the
 * legal path from INITIATED.
 */
public final class PaymentFixtures {

	/** The statuses that the verbs existing today can reach. SETTLED and the dispute states get verbs in later phases. */
	public static final List<PaymentStatus> REACHABLE_TODAY = List.of(PaymentStatus.INITIATED,
			PaymentStatus.PROCESSING, PaymentStatus.AUTHORIZED, PaymentStatus.CAPTURE_PENDING, PaymentStatus.CAPTURED,
			PaymentStatus.VOID_PENDING, PaymentStatus.VOIDED, PaymentStatus.FAILED, PaymentStatus.REFUND_INITIATED,
			PaymentStatus.PARTIALLY_REFUNDED, PaymentStatus.REFUNDED);

	private PaymentFixtures() {
	}

	public static Merchant merchant() {
		return new Merchant("shop@example.com", "{bcrypt}not-a-real-hash", "Test Shop");
	}

	public static Payment newPayment() {
		return new Payment(merchant(), 49_900L, "INR", "Order #1001");
	}

	public static Payment paymentIn(PaymentStatus status) {
		return advance(newPayment(), status);
	}

	/** Moves an existing payment forward to the wanted status along the legal path. */
	public static Payment advance(Payment payment, PaymentStatus status) {
		switch (status) {
			case INITIATED -> {
			}
			case PROCESSING -> payment.markProcessing();
			case AUTHORIZED -> {
				advance(payment, PaymentStatus.PROCESSING);
				payment.markAuthorized("acq_ref_123");
			}
			case CAPTURE_PENDING -> {
				advance(payment, PaymentStatus.AUTHORIZED);
				payment.markCapturePending();
			}
			case CAPTURED -> {
				advance(payment, PaymentStatus.CAPTURE_PENDING);
				payment.markCaptured();
			}
			case VOID_PENDING -> {
				advance(payment, PaymentStatus.AUTHORIZED);
				payment.markVoidPending();
			}
			case VOIDED -> {
				advance(payment, PaymentStatus.VOID_PENDING);
				payment.markVoided();
			}
			case FAILED -> {
				advance(payment, PaymentStatus.PROCESSING);
				payment.markFailed("card_declined");
			}
			case REFUND_INITIATED -> {
				advance(payment, PaymentStatus.CAPTURED);
				payment.markRefundInitiated(1_000L);
			}
			case PARTIALLY_REFUNDED -> {
				advance(payment, PaymentStatus.REFUND_INITIATED);
				payment.applyRefund(1_000L);
			}
			case REFUNDED -> {
				advance(payment, PaymentStatus.CAPTURED);
				payment.markRefundInitiated(payment.getAmountPaise());
				payment.applyRefund(payment.getAmountPaise());
			}
			default -> throw new IllegalArgumentException("No verb reaches " + status + " yet");
		}
		return payment;
	}

}
