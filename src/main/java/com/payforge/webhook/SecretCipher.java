package com.payforge.webhook;

import org.springframework.stereotype.Component;

import com.payforge.common.crypto.AesGcm;

/**
 * Encrypts endpoint signing secrets at rest (AES-256-GCM, see {@link AesGcm}).
 *
 * Why encrypt rather than hash (as API keys do)? To sign a webhook we need the secret itself,
 * so it cannot be one-way. Encrypting means a leaked database dump alone does not reveal every
 * merchant's webhook secret; the key lives in the environment, not the database.
 */
@Component
class SecretCipher {

	private final AesGcm cipher;

	SecretCipher(WebhookProperties properties) {
		this.cipher = new AesGcm(properties.secretKey(), "payforge.webhook.secret-key");
	}

	String encrypt(String plain) {
		return cipher.encrypt(plain);
	}

	String decrypt(String stored) {
		return cipher.decrypt(stored);
	}

}
