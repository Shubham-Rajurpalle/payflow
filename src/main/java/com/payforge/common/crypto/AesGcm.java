package com.payforge.common.crypto;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * AES-256-GCM, the one place in the application that encrypts data at rest.
 *
 * GCM is "authenticated": changing the stored text makes decryption FAIL instead of returning garbage.
 * A fresh random 12-byte IV for every encryption is mandatory; reusing an IV with the same key breaks GCM.
 * The stored form is base64(iv || ciphertext+tag).
 *
 * Each use case gets its OWN key (webhook secrets, cards held during 3-D Secure): one leaked key then
 * exposes one kind of data, not everything.
 */
public final class AesGcm {

	private static final int IV_BYTES = 12;

	private static final int TAG_BITS = 128;

	private final SecretKeySpec key;

	private final String purpose;

	private final SecureRandom random = new SecureRandom();

	/**
	 * @param base64Key base64 of exactly 32 bytes
	 * @param propertyName only used in the error message, so a wrong key names the setting to fix
	 */
	public AesGcm(String base64Key, String propertyName) {
		byte[] raw = Base64.getDecoder().decode(base64Key);
		if (raw.length != 32) {
			throw new IllegalStateException(propertyName + " must be base64 of exactly 32 bytes");
		}
		this.key = new SecretKeySpec(raw, "AES");
		this.purpose = propertyName;
	}

	public String encrypt(String plain) {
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

	public String decrypt(String stored) {
		try {
			byte[] in = Base64.getDecoder().decode(stored);
			Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
			cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, in, 0, IV_BYTES));
			return new String(cipher.doFinal(in, IV_BYTES, in.length - IV_BYTES), StandardCharsets.UTF_8);
		}
		catch (GeneralSecurityException | IllegalArgumentException ex) {
			// Never include the stored text: it is encrypted data we were asked to protect.
			throw new IllegalStateException("Cannot decrypt a value stored under " + purpose, ex);
		}
	}

}
