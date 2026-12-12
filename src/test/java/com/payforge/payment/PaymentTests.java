package com.payforge.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.payforge.common.error.IllegalTransitionException;
import com.payforge.common.error.ValidationException;

/**
 * Unit tests of the entity's behaviour. Still no Spring and no database: a rich
 * entity is an ordinary object, which is the main practical benefit of the style.
 */
class PaymentTests {

	// Each verb, with the status it tries to move the payment to.
	private record Verb(String name, PaymentStatus target, Consumer<Payment> action) {
		@Override
		public String toString() {
			return name;
		}
	}

	private static final List<Verb> VERBS = List.of(
			new Verb("markProcessing", PaymentStatus.PROCESSING, Payment::markProcessing),
			new Verb("markAuthorized", PaymentStatus.AUTHORIZED, p -> p.markAuthorized("acq_ref_999")),
			new Verb("markCapturePending", PaymentStatus.CAPTURE_PENDING, Payment::markCapturePending),
			new Verb("markCaptured", PaymentStatus.CAPTURED, Payment::markCaptured),
			new Verb("markVoidPending", PaymentStatus.VOID_PENDING, Payment::markVoidPending),
			new Verb("markVoided", PaymentStatus.VOIDED, Payment::markVoided),
			new Verb("markRefundInitiated", PaymentStatus.REFUND_INITIATED, p -> p.markRefundInitiated(500L)),
			new Verb("markFailed", PaymentStatus.FAILED, p -> p.markFailed("card_declined")));

	static Stream<Arguments> everyStatusWithEveryVerb() {
		return PaymentFixtures.REACHABLE_TODAY.stream()
			.flatMap(status -> VERBS.stream().map(verb -> Arguments.of(status, verb)));
	}

	@Test
	void aNewPaymentIsInitiatedAndItsCreationIsTheFirstHistoryRow() {
		Payment payment = PaymentFixtures.newPayment();

		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.INITIATED);
		assertThat(payment.getAmountPaise()).isEqualTo(49_900L);
		assertThat(payment.getCurrency()).isEqualTo("INR");
		assertThat(payment.getHistory()).hasSize(1);
		assertThat(payment.getHistory().get(0).getFromStatus()).isNull();
		assertThat(payment.getHistory().get(0).getToStatus()).isEqualTo(PaymentStatus.INITIATED);
	}

	@ParameterizedTest(name = "{0}: {1}")
	@MethodSource("everyStatusWithEveryVerb")
	void aVerbWorksExactlyWhenTheStateMachineAllowsIt(PaymentStatus from, Verb verb) {
		Payment payment = PaymentFixtures.paymentIn(from);
		int historyBefore = payment.getHistory().size();

		if (from.canTransitionTo(verb.target())) {
			verb.action().accept(payment);

			assertThat(payment.getStatus()).isEqualTo(verb.target());
			// Exactly one new history row, describing exactly this move.
			assertThat(payment.getHistory()).hasSize(historyBefore + 1);
			PaymentStatusHistory last = payment.getHistory().get(historyBefore);
			assertThat(last.getFromStatus()).isEqualTo(from);
			assertThat(last.getToStatus()).isEqualTo(verb.target());
		}
		else {
			assertThatThrownBy(() -> verb.action().accept(payment))
				.isInstanceOf(IllegalTransitionException.class)
				.hasMessageContaining(from.name())
				.hasMessageContaining(verb.target().name());

			// A rejected move must leave no trace at all.
			assertThat(payment.getStatus()).isEqualTo(from);
			assertThat(payment.getHistory()).hasSize(historyBefore);
		}
	}

	@Test
	void theHappyPathRecordsEveryStepInOrder() {
		Payment payment = PaymentFixtures.paymentIn(PaymentStatus.REFUNDED);

		assertThat(payment.getHistory()).extracting(PaymentStatusHistory::getToStatus)
			.containsExactly(PaymentStatus.INITIATED, PaymentStatus.PROCESSING, PaymentStatus.AUTHORIZED,
					PaymentStatus.CAPTURE_PENDING, PaymentStatus.CAPTURED, PaymentStatus.REFUND_INITIATED,
					PaymentStatus.REFUNDED);
	}

	@Test
	void aSecondRefundIsPossibleAfterAPartialOne() {
		Payment payment = PaymentFixtures.paymentIn(PaymentStatus.PARTIALLY_REFUNDED);

		long rest = payment.refundableAmountPaise();
		payment.markRefundInitiated(rest);
		payment.applyRefund(rest);

		assertThat(payment.getStatus()).isEqualTo(PaymentStatus.REFUNDED);
		assertThat(payment.getAmountRefundedPaise()).isEqualTo(payment.getAmountPaise());
		assertThat(payment.refundableAmountPaise()).isZero();
	}

	@Test
	void authorizingStoresTheBanksReference() {
		Payment payment = PaymentFixtures.paymentIn(PaymentStatus.AUTHORIZED);

		assertThat(payment.getAcquirerRef()).isEqualTo("acq_ref_123");
	}

	@Test
	void failingStoresTheReasonOnThePaymentAndInTheHistory() {
		Payment payment = PaymentFixtures.paymentIn(PaymentStatus.FAILED);

		assertThat(payment.getFailureReason()).isEqualTo("card_declined");
		assertThat(payment.getHistory().get(payment.getHistory().size() - 1).getReason()).isEqualTo("card_declined");
	}

	@Test
	void anIllegalTransitionCarriesAStableErrorCode() {
		Payment payment = PaymentFixtures.paymentIn(PaymentStatus.VOIDED);

		assertThatThrownBy(payment::markCaptured).isInstanceOfSatisfying(IllegalTransitionException.class, ex -> {
			assertThat(ex.getCode()).isEqualTo("illegal_transition");
			assertThat(ex.getFrom()).isEqualTo("VOIDED");
			assertThat(ex.getTo()).isEqualTo("CAPTURED");
		});
	}

	@Test
	void theHistoryCannotBeEditedFromOutside() {
		Payment payment = PaymentFixtures.newPayment();

		assertThatThrownBy(() -> payment.getHistory().clear()).isInstanceOf(UnsupportedOperationException.class);
	}

	@ParameterizedTest
	@ValueSource(longs = { 0, -1, -49_900 })
	void theAmountMustBePositive(long amountPaise) {
		assertThatThrownBy(() -> new Payment(PaymentFixtures.merchant(), amountPaise, "INR", null))
			.isInstanceOf(ValidationException.class);
	}

	@ParameterizedTest
	@ValueSource(strings = { "inr", "IN", "INRR", "I1R", "", "₹" })
	void theCurrencyMustBeAThreeLetterUpperCaseCode(String currency) {
		assertThatThrownBy(() -> new Payment(PaymentFixtures.merchant(), 100, currency, null))
			.isInstanceOf(ValidationException.class);
	}

	@Test
	void aMerchantIsRequired() {
		assertThatThrownBy(() -> new Payment(null, 100, "INR", null)).isInstanceOf(ValidationException.class);
	}

}
