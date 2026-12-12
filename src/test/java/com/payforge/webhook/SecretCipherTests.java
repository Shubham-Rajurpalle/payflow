package com.payforge.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Base64;
import java.util.List;

import org.junit.jupiter.api.Test;

class SecretCipherTests {

	private static SecretCipher cipher(byte fill) {
		byte[] key = new byte[32];
		java.util.Arrays.fill(key, fill);
		return new SecretCipher(new WebhookProperties(Base64.getEncoder().encodeToString(key), false, false,
				Duration.ofSeconds(5), List.of(Duration.ofMinutes(1)), Duration.ofMinutes(2), Duration.ofMinutes(5),
				20, 20));
	}

	@Test
	void roundTrips() {
		SecretCipher c = cipher((byte) 1);
		assertThat(c.decrypt(c.encrypt("whsec_abc"))).isEqualTo("whsec_abc");
	}

	@Test
	void theCiphertextDoesNotContainThePlaintextAndDiffersEveryTime() {
		SecretCipher c = cipher((byte) 1);
		String a = c.encrypt("whsec_abc");
		String b = c.encrypt("whsec_abc");
		assertThat(a).doesNotContain("whsec").isNotEqualTo(b); // fresh random IV each time
	}

	@Test
	void aTamperedValueFailsToDecryptInsteadOfReturningGarbage() {
		SecretCipher c = cipher((byte) 1);
		byte[] raw = Base64.getDecoder().decode(c.encrypt("whsec_abc"));
		raw[raw.length - 1] ^= 1;
		String tampered = Base64.getEncoder().encodeToString(raw);
		assertThatThrownBy(() -> c.decrypt(tampered)).isInstanceOf(IllegalStateException.class);
	}

	@Test
	void aDifferentKeyCannotDecrypt() {
		String stored = cipher((byte) 1).encrypt("whsec_abc");
		assertThatThrownBy(() -> cipher((byte) 2).decrypt(stored)).isInstanceOf(IllegalStateException.class);
	}

	@Test
	void aKeyOfTheWrongLengthIsRefusedAtStartup() {
		String shortKey = Base64.getEncoder().encodeToString(new byte[16]);
		assertThatThrownBy(() -> new SecretCipher(new WebhookProperties(shortKey, false, false, Duration.ofSeconds(5),
				List.of(Duration.ofMinutes(1)), Duration.ofMinutes(2), Duration.ofMinutes(5), 20, 20)))
			.isInstanceOf(IllegalStateException.class);
	}

}
