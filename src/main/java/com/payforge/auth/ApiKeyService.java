package com.payforge.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.payforge.audit.Auditable;
import com.payforge.common.error.NotFoundException;
import com.payforge.merchant.MerchantService;

import lombok.RequiredArgsConstructor;

/**
 * API keys: the credential a merchant's SERVER uses (a server cannot type a password
 * into a login form). A key has two parts, the same idea as Stripe's:
 *
 * <ul>
 * <li>{@code pk_live_...}: the public id. Shown in the dashboard, safe to log.</li>
 * <li>{@code sk_live_...}: the secret. Shown once, at creation. We store only SHA-256(secret).</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class ApiKeyService {

	static final String KEY_ID_PREFIX = "pk_live_";

	static final String SECRET_PREFIX = "sk_live_";

	private static final Duration LAST_USED_PRECISION = Duration.ofMinutes(1);

	private final ApiKeyRepository apiKeys;

	private final MerchantService merchants;

	private final Clock clock;

	@Transactional
	@Auditable(value = "API_KEY_CREATE", resource = "api_key", resourceId = "#result.id()", details = "'name=' + #name")
	public CreatedApiKeyResponse create(UUID merchantId, String name) {
		String keyId = SecretTokens.random(KEY_ID_PREFIX, 16);
		String secret = SecretTokens.random(SECRET_PREFIX, 32);
		ApiKey key = apiKeys
			.save(new ApiKey(merchants.reference(merchantId), keyId, SecretTokens.sha256Hex(secret), name));
		return new CreatedApiKeyResponse(key.getId(), key.getKeyId(), key.getName(), secret, key.getCreatedAt());
	}

	@Transactional(readOnly = true)
	public List<ApiKeyResponse> list(UUID merchantId) {
		return apiKeys.findByMerchantIdOrderByIdDesc(merchantId).stream().map(ApiKeyResponse::from).toList();
	}

	/**
	 * Revoking is a soft delete: the row stays (with revoked_at set) so there is a record
	 * of which key existed when. Revoking twice is not an error.
	 */
	@Transactional
	@Auditable(value = "API_KEY_REVOKE", resource = "api_key", resourceId = "#apiKeyId")
	public void revoke(UUID merchantId, UUID apiKeyId) {
		ApiKey key = apiKeys.findByIdAndMerchantId(apiKeyId, merchantId)
			.orElseThrow(() -> new NotFoundException("API key"));
		// No save() call: the entity is "managed", so Hibernate notices the changed field
		// and writes the UPDATE at commit (dirty checking).
		key.revoke(clock.instant());
	}

	/**
	 * Called by the security filter for each request that carries an API-key secret.
	 *
	 * @param expectedKeyId the pk_live_ id when the caller sent one (HTTP Basic), else null
	 * @return who the key belongs to, or empty if the secret is unknown, revoked, or its merchant is suspended
	 */
	@Transactional
	public Optional<MerchantPrincipal> authenticate(String secret, String expectedKeyId) {
		// Lookup by hash through the unique index. The secret is never compared character
		// by character against a stored value, so there is no timing leak to worry about.
		Optional<ApiKey> found = apiKeys.findWithMerchantBySecretHash(SecretTokens.sha256Hex(secret))
			.filter(ApiKey::isActive)
			.filter(key -> key.getMerchant().isActive())
			.filter(key -> expectedKeyId == null || sameText(expectedKeyId, key.getKeyId()));
		found.ifPresent(key -> {
			Instant now = clock.instant();
			apiKeys.touchLastUsed(key.getId(), now, now.minus(LAST_USED_PRECISION));
		});
		return found.map(key -> MerchantPrincipal.apiKey(key.getMerchant().getId(), key.getId()));
	}

	// Constant-time comparison: takes the same time whether the first or the last character differs.
	private static boolean sameText(String a, String b) {
		return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
	}

}
