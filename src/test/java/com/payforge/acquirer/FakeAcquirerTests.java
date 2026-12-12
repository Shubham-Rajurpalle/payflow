package com.payforge.acquirer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.payforge.acquirer.AcquirerResult.Approved;
import com.payforge.acquirer.AcquirerResult.Declined;

/**
 * The fake bank is test infrastructure for everything that follows, so its own
 * behaviour is pinned down here first. Plain unit tests: no Spring.
 */
class FakeAcquirerTests {

	static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-07T10:00:00Z"), ZoneOffset.UTC);

	FakeAcquirer bank;

	@BeforeEach
	void setUp() {
		bank = new FakeAcquirer(new FakeAcquirerProperties(Duration.ZERO, 0, 0, true), CLOCK);
	}

	private static AuthorizationRequest auth(String reference, TestCard card) {
		return new AuthorizationRequest(reference, 49_900L, "INR", new CardDetails(card.number(), 12, 2035, "123"));
	}

	private String authorizedRef(TestCard card) {
		return ((Approved) bank.authorize(auth("auth:" + card, card))).acquirerRef();
	}

	// ---------- authorize ----------

	@Test
	void aNormalCardIsApprovedAndGetsABankReference() {
		AcquirerResult result = bank.authorize(auth("auth:1", TestCard.APPROVED));

		assertThat(result).isInstanceOfSatisfying(Approved.class,
				approved -> assertThat(approved.acquirerRef()).startsWith("fake_auth_"));
	}

	@Test
	void theDeclineCardsAreDeclinedWithTheirOwnCodes() {
		assertThat(bank.authorize(auth("a", TestCard.DECLINED))).isEqualTo(
				new Declined("card_declined", "The card was declined"));
		assertThat(((Declined) bank.authorize(auth("b", TestCard.INSUFFICIENT_FUNDS))).code())
			.isEqualTo("insufficient_funds");
		assertThat(((Declined) bank.authorize(auth("c", TestCard.EXPIRED))).code()).isEqualTo("expired_card");
	}

	@Test
	void aCardPastItsExpiryDateIsDeclined() {
		AuthorizationRequest lastMonth = new AuthorizationRequest("auth:old", 100L, "INR",
				new CardDetails(TestCard.APPROVED.number(), 11, 2026, "123"));
		AuthorizationRequest thisMonth = new AuthorizationRequest("auth:current", 100L, "INR",
				new CardDetails(TestCard.APPROVED.number(), 12, 2026, "123"));

		assertThat(((Declined) bank.authorize(lastMonth)).code()).isEqualTo("expired_card");
		// A card is valid through the last day of its expiry month.
		assertThat(bank.authorize(thisMonth)).isInstanceOf(Approved.class);
	}

	// ---------- idempotency and status ----------

	@Test
	void theSameReferenceSentTwiceIsProcessedOnceAndGetsTheSameAnswer() {
		AcquirerResult first = bank.authorize(auth("auth:same", TestCard.APPROVED));
		AcquirerResult second = bank.authorize(auth("auth:same", TestCard.APPROVED));

		// Same bank reference: the bank did not reserve the money a second time.
		assertThat(second).isEqualTo(first);
		assertThat(bank.callCount("auth:same")).isEqualTo(2);
	}

	@Test
	void statusReportsWhatTheBankDidOrEmptyIfItNeverSawTheReference() {
		AcquirerResult result = bank.authorize(auth("auth:known", TestCard.APPROVED));

		assertThat(bank.status("auth:known")).contains(result);
		assertThat(bank.status("auth:never-sent")).isEmpty();
	}

	// ---------- the three failure kinds ----------

	@Test
	void aLostResponseThrowsTimeoutButTheBankDidTheWork() {
		assertThatThrownBy(() -> bank.authorize(auth("auth:lost-response", TestCard.AUTHORIZE_TIMEOUT_APPROVED)))
			.isInstanceOf(AcquirerTimeoutException.class);

		// This is why a timeout must never be read as "failed".
		assertThat(bank.status("auth:lost-response")).get().isInstanceOf(Approved.class);
	}

	@Test
	void aLostRequestThrowsTheSameTimeoutButTheBankDidNothing() {
		assertThatThrownBy(() -> bank.authorize(auth("auth:lost-request", TestCard.AUTHORIZE_TIMEOUT_LOST)))
			.isInstanceOf(AcquirerTimeoutException.class);

		// From the caller's side the two timeouts look identical. Only status() tells them apart.
		assertThat(bank.status("auth:lost-request")).isEmpty();
	}

	@Test
	void anUnreachableBankThrowsUnavailableAndRecordsNothing() {
		assertThatThrownBy(() -> bank.authorize(auth("auth:down", TestCard.BANK_UNAVAILABLE)))
			.isInstanceOf(AcquirerUnavailableException.class);

		assertThat(bank.status("auth:down")).isEmpty();
	}

	// ---------- capture, void, refund follow the card's script ----------

	@Test
	void captureVoidAndRefundSucceedForANormalCard() {
		String ref = authorizedRef(TestCard.APPROVED);

		assertThat(bank.capture("capture:1", ref, 49_900L)).isInstanceOf(Approved.class);
		assertThat(bank.refund("refund:1", ref, 10_000L)).isInstanceOf(Approved.class);
		assertThat(bank.voidAuthorization("void:1", ref)).isInstanceOf(Approved.class);
	}

	@Test
	void theCaptureScriptsTimeOutOrDecline() {
		String timesOut = authorizedRef(TestCard.CAPTURE_TIMEOUT);
		String declines = authorizedRef(TestCard.CAPTURE_DECLINED);

		assertThatThrownBy(() -> bank.capture("capture:t", timesOut, 100L)).isInstanceOf(AcquirerTimeoutException.class);
		assertThat(bank.status("capture:t")).get().isInstanceOf(Approved.class);
		assertThat(((Declined) bank.capture("capture:d", declines, 100L)).code()).isEqualTo("capture_declined");
	}

	@Test
	void theRefundAndVoidScriptsTimeOutOrDecline() {
		String refundDeclines = authorizedRef(TestCard.REFUND_DECLINED);
		String refundTimesOut = authorizedRef(TestCard.REFUND_TIMEOUT);
		String voidTimesOut = authorizedRef(TestCard.VOID_TIMEOUT);

		assertThat(((Declined) bank.refund("refund:d", refundDeclines, 100L)).code()).isEqualTo("refund_declined");
		assertThatThrownBy(() -> bank.refund("refund:t", refundTimesOut, 100L))
			.isInstanceOf(AcquirerTimeoutException.class);
		assertThatThrownBy(() -> bank.voidAuthorization("void:t", voidTimesOut))
			.isInstanceOf(AcquirerTimeoutException.class);
		assertThat(bank.status("void:t")).get().isInstanceOf(Approved.class);
	}

	@Test
	void anAuthorizationFromBeforeARestartIsTreatedAsANormalCard() {
		assertThat(bank.capture("capture:old", "fake_auth_from_another_life", 100L)).isInstanceOf(Approved.class);
	}

	// ---------- the knobs ----------

	@Test
	void failureRateOneMeansTheBankIsNeverReached() {
		bank.setFailureRate(1.0);

		assertThatThrownBy(() -> bank.authorize(auth("auth:f", TestCard.APPROVED)))
			.isInstanceOf(AcquirerUnavailableException.class);
		assertThat(bank.status("auth:f")).isEmpty();
	}

	@Test
	void timeoutRateOneMeansEveryAnswerIsLostAfterTheWorkWasDone() {
		bank.setTimeoutRate(1.0);

		assertThatThrownBy(() -> bank.authorize(auth("auth:t", TestCard.APPROVED)))
			.isInstanceOf(AcquirerTimeoutException.class);
		assertThat(bank.status("auth:t")).get().isInstanceOf(Approved.class);
	}

	@Test
	void latencyMakesEveryCallTakeAtLeastThatLong() {
		bank.setLatency(Duration.ofMillis(60));

		long start = System.nanoTime();
		bank.authorize(auth("auth:slow", TestCard.APPROVED));

		assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(55));
	}

	// ---------- card details ----------

	@Test
	void cardDetailsNeverPrintTheNumberOrTheCvv() {
		CardDetails card = new CardDetails("4111111111111111", 12, 2035, "987");

		assertThat(card.toString()).isEqualTo("CardDetails[visa ****1111]").doesNotContain("987");
	}

	@Test
	void theBrandComesFromTheFirstDigits() {
		assertThat(new CardDetails("4111111111111111", 1, 2035, "1").brand()).isEqualTo("visa");
		assertThat(new CardDetails("5555555555554444", 1, 2035, "1").brand()).isEqualTo("mastercard");
		assertThat(new CardDetails("378282246310005", 1, 2035, "1").brand()).isEqualTo("amex");
		assertThat(new CardDetails("6521111111111117", 1, 2035, "1").brand()).isEqualTo("rupay");
		assertThat(new CardDetails("9999999999999995", 1, 2035, "1").brand()).isEqualTo("unknown");
	}

}
