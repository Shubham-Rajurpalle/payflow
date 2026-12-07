package com.payforge.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

/**
 * Plain unit tests: no Spring, no database. JwtService takes its settings and its
 * clock through the constructor, so a test can simply build one, including one whose
 * clock is in the past to produce an already-expired token.
 */
class JwtServiceTests {

	static final String SECRET = base64("unit-test-signing-key-0123456789-abcdefgh");

	static final String OTHER_SECRET = base64("a-different-signing-key-0123456789-abcdef");

	static final Instant NOW = Instant.parse("2026-12-07T10:00:00Z");

	static String base64(String text) {
		return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
	}

	static SecurityProperties properties(String secret) {
		return new SecurityProperties(new SecurityProperties.Jwt(secret, Duration.ofMinutes(15)), Duration.ofDays(14),
				4, List.of());
	}

	static JwtService serviceAt(Instant time, String secret) {
		return new JwtService(properties(secret), Clock.fixed(time, ZoneOffset.UTC));
	}

	@Test
	void aTokenWeIssuedVerifiesAndCarriesTheMerchantId() {
		JwtService jwt = serviceAt(NOW, SECRET);
		UUID merchantId = UUID.randomUUID();

		String token = jwt.issue(merchantId);

		assertThat(token.split("\\.")).hasSize(3);
		assertThat(jwt.verify(token)).contains(merchantId);
	}

	@Test
	void thePayloadIsReadableByAnyoneSoItHoldsNoSecrets() {
		String token = serviceAt(NOW, SECRET).issue(UUID.randomUUID());

		String payload = new String(Base64.getUrlDecoder().decode(token.split("\\.")[1]), StandardCharsets.UTF_8);

		// Encoded, not encrypted: these claims are visible to whoever holds the token.
		assertThat(payload).contains("\"iss\":\"payforge\"").contains("\"sub\"").contains("\"exp\"").contains("\"jti\"");
		assertThat(payload).doesNotContain("email").doesNotContain("password");
	}

	@Test
	void aTokenIsAcceptedUntilItsLastSecondAndRejectedAfter() {
		String token = serviceAt(NOW, SECRET).issue(UUID.randomUUID());

		assertThat(serviceAt(NOW.plus(Duration.ofMinutes(14)), SECRET).verify(token)).isPresent();
		assertThat(serviceAt(NOW.plus(Duration.ofMinutes(15)).plusSeconds(1), SECRET).verify(token)).isEmpty();
	}

	@Test
	void aTokenSignedWithAnotherKeyIsRejected() {
		String forged = serviceAt(NOW, OTHER_SECRET).issue(UUID.randomUUID());

		assertThat(serviceAt(NOW, SECRET).verify(forged)).isEmpty();
	}

	@Test
	void changingThePayloadBreaksTheSignature() {
		JwtService jwt = serviceAt(NOW, SECRET);
		String[] parts = jwt.issue(UUID.randomUUID()).split("\\.");
		// An attacker rewrites "sub" to another merchant's id and keeps the old signature.
		String payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
		String tampered = payload.replaceFirst("\"sub\":\"[^\"]+\"", "\"sub\":\"" + UUID.randomUUID() + "\"");
		String forged = parts[0] + "." + base64Url(tampered) + "." + parts[2];

		assertThat(tampered).isNotEqualTo(payload);
		assertThat(jwt.verify(forged)).isEmpty();
	}

	@Test
	void anUnsignedTokenWithAlgNoneIsRejected() {
		// The classic attack: declare "no signature needed" in the header and send no signature.
		String header = base64Url("{\"alg\":\"none\",\"typ\":\"JWT\"}");
		String payload = base64Url("{\"iss\":\"payforge\",\"sub\":\"" + UUID.randomUUID() + "\",\"exp\":"
				+ NOW.plusSeconds(600).getEpochSecond() + "}");

		assertThat(serviceAt(NOW, SECRET).verify(header + "." + payload + ".")).isEmpty();
	}

	@Test
	void garbageIsRejectedWithoutAnException() {
		JwtService jwt = serviceAt(NOW, SECRET);

		assertThat(jwt.verify("")).isEmpty();
		assertThat(jwt.verify("not-a-jwt")).isEmpty();
		assertThat(jwt.verify("a.b.c")).isEmpty();
	}

	@Test
	void aShortOrMalformedSecretStopsStartup() {
		assertThatThrownBy(() -> serviceAt(NOW, base64("too-short"))).isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("at least 32 bytes");
		assertThatThrownBy(() -> serviceAt(NOW, "***not base64***")).isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("Base64");
	}

	@Test
	void theSecretNeverAppearsInToString() {
		assertThat(properties(SECRET).toString()).doesNotContain(SECRET).contains("***");
	}

	private static String base64Url(String text) {
		return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
	}

}
