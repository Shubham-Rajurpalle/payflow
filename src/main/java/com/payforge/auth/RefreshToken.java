package com.payforge.auth;

import java.time.Instant;
import java.util.UUID;

import org.hibernate.annotations.UuidGenerator;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * One refresh token, stored as a hash. A refresh token is a long random string the
 * dashboard swaps for a new access token when the old one expires (every 15 minutes),
 * so the user does not have to type the password again.
 *
 * Unlike the access token it lives in the database, which is what makes it revocable:
 * logout sets revoked_at and the session is over.
 *
 * It does not extend BaseEntity: the only change a row ever sees is revoked_at being
 * set by one UPDATE statement, so it needs no version and no updated_at.
 */
@Entity
@Table(name = "refresh_tokens")
@EntityListeners(AuditingEntityListener.class)
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class RefreshToken {

	@Id
	@UuidGenerator(style = UuidGenerator.Style.VERSION_7)
	@Column(nullable = false, updatable = false)
	private UUID id;

	// A plain id instead of @ManyToOne Merchant: this class never needs the merchant's
	// data, and keeping it to an id keeps the auth module out of the merchant entity.
	@Column(name = "merchant_id", nullable = false, updatable = false)
	private UUID merchantId;

	/** Shared by a token and all the tokens rotated from it. See AuthService.refresh. */
	@Column(name = "family_id", nullable = false, updatable = false)
	private UUID familyId;

	@Column(name = "token_hash", nullable = false, unique = true, updatable = false, length = 64)
	private String tokenHash;

	@Column(name = "expires_at", nullable = false, updatable = false)
	private Instant expiresAt;

	@Column(name = "revoked_at")
	private Instant revokedAt;

	@CreatedDate
	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	RefreshToken(UUID merchantId, UUID familyId, String tokenHash, Instant expiresAt) {
		this.merchantId = merchantId;
		this.familyId = familyId;
		this.tokenHash = tokenHash;
		this.expiresAt = expiresAt;
	}

	boolean isRevoked() {
		return revokedAt != null;
	}

}
