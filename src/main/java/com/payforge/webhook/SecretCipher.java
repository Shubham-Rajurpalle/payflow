package com.payforge.webhook;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.stereotype.Component;

/**
 * Encrypts endpoint signing secrets at rest with AES-256-GCM.
 *
 * Why encrypt rather than hash (as API keys do)? To sign a webhook we need the secret itself,
 * so it cannot be one-way. Encrypting means a leaked database dump alone does not reveal every
 * merchant's webhook secret; the key lives in the environment, not the database.
 *
 * GCM is "authenticated": tampering with the stored text makes decryption fail instead of
 * returning garbage. A fresh random 12-byte IV per encryption is mandatory; reusing an IV with
 * the same key breaks GCM.
 */
@Component
class SecretCipher {

	private static final int IV_BYTES = 12;

	private static final int TAG_BITS = 128;

	private final SecretKeySpec key;

	private final SecureRandom random = new SecureRandom();

	SecretCipher(WebhookProperties properties) {
		byte[] raw = Base64.getDecoder().decode(properties.secretKey());
		if (raw.length != 32) {
			throw new IllegalStateException("payforge.webhook.secret-key must be base64 of exactly 32 bytes");
		}
		this.key = new SecretKeySpec(raw, "AES");
	}

	String encrypt(String plain) {
		try {
			byte[] iv = new byte[IV_BYTES];
			random.nextBytes(iv);
			Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
			cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
			byte[] cipherText = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
			byte[] out = new byte[iv.length + cipherText.length];
			System.arraycopy(iv, 0, out, 0, iv.length);
			System.arraycopy(cipherText, 0, out, iv.length, cipherText.length);
			return Base64.getEncoder().encodeToString(out);
		}
		catch (GeneralSecurityException ex) {
			throw new IllegalStateException(ex);
		}
	}

	String decrypt(String stored) {
		try {
			byte[] in = Base64.getDecoder().decode(stored);
			Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
			cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, in, 0, IV_BYTES));
			return new String(cipher.doFinal(in, IV_BYTES, in.length - IV_BYTES), StandardCharsets.UTF_8);
		}
		catch (GeneralSecurityException ex) {
			throw new IllegalStateException("Cannot decrypt a stored webhook secret", ex);
		}
	}

}
