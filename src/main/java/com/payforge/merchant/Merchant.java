package com.payforge.merchant;

import java.util.Locale;

import com.payforge.common.error.ValidationException;
import com.payforge.common.persistence.BaseEntity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/** A business that accepts payments through PayForge. */
@Entity
@Table(name = "merchants")
@Getter
// JPA must be able to create an empty instance before filling the fields from a
// row, so a no-argument constructor is required. "protected" lets Hibernate use it
// while application code is forced through the real constructor below.
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Merchant extends BaseEntity {

	@Column(nullable = false, unique = true, length = 254)
	private String email;

	@Column(name = "password_hash", nullable = false, length = 100)
	private String passwordHash;

	@Column(name = "business_name", nullable = false, length = 200)
	private String businessName;

	// STRING stores "ACTIVE". The default, ORDINAL, stores 0, 1, ... by position: add
	// or reorder a constant and every existing row silently means something else.
	@Enumerated(EnumType.STRING)
	@Column(nullable = false, length = 20)
	private MerchantStatus status;

	public Merchant(String email, String passwordHash, String businessName) {
		if (email == null || email.isBlank()) {
			throw new ValidationException("email is required");
		}
		if (passwordHash == null || passwordHash.isBlank()) {
			throw new ValidationException("password hash is required");
		}
		if (businessName == null || businessName.isBlank()) {
			throw new ValidationException("business name is required");
		}
		this.email = normalizeEmail(email);
		this.passwordHash = passwordHash;
		this.businessName = businessName.trim();
		this.status = MerchantStatus.ACTIVE;
	}

	/** One spelling per address, so the UNIQUE constraint also catches "A@x.com" vs "a@x.com". */
	public static String normalizeEmail(String email) {
		return email.trim().toLowerCase(Locale.ROOT);
	}

	public void suspend() {
		this.status = MerchantStatus.SUSPENDED;
	}

	public void reactivate() {
		this.status = MerchantStatus.ACTIVE;
	}

	public boolean isActive() {
		return status == MerchantStatus.ACTIVE;
	}

}
