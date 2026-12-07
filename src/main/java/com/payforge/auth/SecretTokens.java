package com.payforge.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/** Creates and hashes the random secrets we hand out: API-key secrets and refresh tokens. */
final class SecretTokens {

	// SecureRandom, never java.util.Random: Random's output can be predicted from a few samples.
	private static final SecureRandom RANDOM = new SecureRandom();

	private SecretTokens() {
	}

	/** prefix + {@code bytes} random bytes in URL-safe Base64. 32 bytes = 256 bits = unguessable. */
	static String random(String prefix, int bytes) {
		byte[] buffer = new byte[bytes];
		RANDOM.nextBytes(buffer);
		return prefix + Base64.getUrlEncoder().withoutPadding().encodeToString(buffer);
	}

	/**
	 * SHA-256 as 64 hex characters. This is what we store instead of the secret.
	 *
	 * Why plain SHA-256 here but slow BCrypt for passwords? BCrypt is slow to make guessing
	 * a human-chosen password expensive. These secrets are 256 random bits: there is nothing
	 * to guess, so a fast hash is safe, and it has to be fast because it runs on every API call.
	 */
	static String sha256Hex(String value) {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
		}
		catch (NoSuchAlgorithmException ex) {
			// Every Java runtime is required to ship SHA-256.
			throw new IllegalStateException(ex);
		}
	}

}
