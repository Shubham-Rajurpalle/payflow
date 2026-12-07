package com.payforge.merchant;

import java.util.UUID;

/**
 * The little the auth module needs to check a login. Handing over this record instead
 * of the Merchant entity keeps the entity (and its lazy-loading rules) inside this module.
 */
public record MerchantCredentials(UUID merchantId, String passwordHash, boolean active) {

	// A record's generated toString() prints every field. Hashes do not belong in logs.
	@Override
	public String toString() {
		return "MerchantCredentials[merchantId=" + merchantId + ", active=" + active + "]";
	}

}
