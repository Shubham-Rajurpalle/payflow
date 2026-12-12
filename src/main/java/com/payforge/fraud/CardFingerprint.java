package com.payforge.fraud;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.stereotype.Component;

/**
 * A stable pseudonym for a card number: the same card always gives the same fingerprint, but the number cannot
 * be recovered from it. This is what goes into Redis keys and logs instead of the card number.
 *
 * HMAC with a secret key, not a plain hash: there are only about 10^15 possible card numbers, so an unkeyed
 * hash of one could be reversed by trying them all. Without the key, an attacker cannot do that.
 */
@Component
class CardFingerprint {

	private final SecretKeySpec key;

	CardFingerprint(FraudProperties properties) {
		this.key = new SecretKeySpec(properties.hashSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256");
	}

	String of(String cardNumber) {
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(key);
			return HexFormat.of().formatHex(mac.doFinal(cardNumber.getBytes(StandardCharsets.UTF_8)), 0, 16);
		}
		catch (GeneralSecurityException ex) {
			throw new IllegalStateException(ex);
		}
	}

}
