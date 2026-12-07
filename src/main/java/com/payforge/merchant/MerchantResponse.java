package com.payforge.merchant;

import java.time.Instant;
import java.util.UUID;

/** What the API shows of a merchant. No password hash, no version: entities never leave the service. */
public record MerchantResponse(UUID id, String email, String businessName, MerchantStatus status, Instant createdAt) {

	static MerchantResponse from(Merchant merchant) {
		return new MerchantResponse(merchant.getId(), merchant.getEmail(), merchant.getBusinessName(),
				merchant.getStatus(), merchant.getCreatedAt());
	}

}
