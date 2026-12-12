package com.payforge.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;

/** Known issue 7: the signature must include a timestamp and be compared in constant time. */
class WebhookSignatureTests {

	private static final String SECRET = "whsec_test_secret";

	private static final String BODY = "{\"id\":\"evt_1\",\"type\":\"payment.captured\"}";

	private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");

	private static final Duration TOLERANCE = Duration.ofMinutes(5);

	@Test
	void theHeaderHasTheDocumentedFormat() {
		String header = WebhookSignature.header(SECRET, 1_700_000_000L, BODY);
		assertThat(header).matches("t=1700000000,v1=[0-9a-f]{64}");
	}

	@Test
	void theSameInputAlwaysGivesTheSameSignature() {
		assertThat(WebhookSignature.header(SECRET, 5L, BODY)).isEqualTo(WebhookSignature.header(SECRET, 5L, BODY));
	}

	@Test
	void theTimestampIsPartOfTheSignedText() {
		// Same body, same secret, different time: different signature. This is what stops a replay with a new timestamp.
		assertThat(WebhookSignature.header(SECRET, 100L, BODY).split("v1=")[1])
			.isNotEqualTo(WebhookSignature.header(SECRET, 101L, BODY).split("v1=")[1]);
	}

	@Test
	void aFreshSignatureVerifies() {
		String header = WebhookSignature.header(SECRET, NOW.getEpochSecond(), BODY);
		assertThat(WebhookSignature.verify(SECRET, header, BODY, TOLERANCE, NOW)).isTrue();
	}

	@Test
	void aChangedBodyIsRejected() {
		String header = WebhookSignature.header(SECRET, NOW.getEpochSecond(), BODY);
		assertThat(WebhookSignature.verify(SECRET, header, BODY + " ", TOLERANCE, NOW)).isFalse();
	}

	@Test
	void aWrongSecretIsRejected() {
		String header = WebhookSignature.header("whsec_other", NOW.getEpochSecond(), BODY);
		assertThat(WebhookSignature.verify(SECRET, header, BODY, TOLERANCE, NOW)).isFalse();
	}

	@Test
	void anOldSignatureIsRejectedEvenThoughTheMathIsRight() {
		String header = WebhookSignature.header(SECRET, NOW.minusSeconds(301).getEpochSecond(), BODY);
		assertThat(WebhookSignature.verify(SECRET, header, BODY, TOLERANCE, NOW)).isFalse();
		String justInside = WebhookSignature.header(SECRET, NOW.minusSeconds(299).getEpochSecond(), BODY);
		assertThat(WebhookSignature.verify(SECRET, justInside, BODY, TOLERANCE, NOW)).isTrue();
	}

	@Test
	void aSignatureFromTheFarFutureIsRejectedToo() {
		String header = WebhookSignature.header(SECRET, NOW.plusSeconds(3600).getEpochSecond(), BODY);
		assertThat(WebhookSignature.verify(SECRET, header, BODY, TOLERANCE, NOW)).isFalse();
	}

	@Test
	void replacingTheTimestampInTheHeaderBreaksTheSignature() {
		String header = WebhookSignature.header(SECRET, NOW.minusSeconds(3600).getEpochSecond(), BODY);
		String forged = header.replaceFirst("t=\\d+", "t=" + NOW.getEpochSecond());
		assertThat(WebhookSignature.verify(SECRET, forged, BODY, TOLERANCE, NOW)).isFalse();
	}

	@Test
	void severalV1ValuesAreAcceptedForSecretRotation() {
		long t = NOW.getEpochSecond();
		String oldSig = WebhookSignature.header("whsec_old", t, BODY).split("v1=")[1];
		String newSig = WebhookSignature.header(SECRET, t, BODY).split("v1=")[1];
		assertThat(WebhookSignature.verify(SECRET, "t=" + t + ",v1=" + oldSig + ",v1=" + newSig, BODY, TOLERANCE, NOW))
			.isTrue();
	}

	@Test
	void malformedHeadersAreRejectedWithoutThrowing() {
		for (String header : new String[] { null, "", "garbage", "t=abc,v1=00", "v1=00", "t=1", "t=,v1=", ",,," }) {
			assertThat(WebhookSignature.verify(SECRET, header, BODY, TOLERANCE, NOW)).as(String.valueOf(header))
				.isFalse();
		}
	}

}
