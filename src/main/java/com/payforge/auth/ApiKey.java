package com.payforge.auth;

import java.time.Instant;

import com.payforge.common.error.ValidationException;
import com.payforge.common.persistence.BaseEntity;
import com.payforge.merchant.Merchant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * A credential a merchant's server uses to call the API. Only the table and the
 * mapping exist in Phase 1; creating and checking keys is Phase 2.
 */
@Entity
@Table(name = "api_keys")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ApiKey extends BaseEntity {

	// LAZY: loading an API key does not also load its merchant until someone calls
	// getMerchant(). The JPA default for @ManyToOne is EAGER, which quietly adds a
	// join (or an extra query) to every single load.
	@ManyToOne(fetch = FetchType.LAZY, optional = false)
	@JoinColumn(name = "merchant_id", nullable = false, updatable = false)
	private Merchant merchant;

	/** Public identifier (pk_live_...). Safe to display and to log. */
	@Column(name = "key_id", nullable = false, unique = true, updatable = false, length = 40)
	private String keyId;

	/** SHA-256 of the secret. The secret is shown once at creation and never stored. */
	@Column(name = "secret_hash", nullable = false, updatable = false, length = 64)
	private String secretHash;

	@Column(nullable = false, length = 100)
	private String name;

	@Column(name = "last_used_at")
	private Instant lastUsedAt;

	@Column(name = "revoked_at")
	private Instant revokedAt;

	public ApiKey(Merchant merchant, String keyId, String secretHash, String name) {
		if (merchant == null || keyId == null || secretHash == null || name == null || name.isBlank()) {
			throw new ValidationException("merchant, keyId, secretHash and name are required");
		}
		this.merchant = merchant;
		this.keyId = keyId;
		this.secretHash = secretHash;
		this.name = name.trim();
	}

	/** Revoking twice keeps the first timestamp: the operation is idempotent. */
	public void revoke(Instant now) {
		if (revokedAt == null) {
			revokedAt = now;
		}
	}

	public boolean isActive() {
		return revokedAt == null;
	}

}
