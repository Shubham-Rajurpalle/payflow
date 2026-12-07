package com.payforge.auth;

import java.time.Instant;
import java.util.UUID;

/**
 * The reply to "create API key": the only time the secret is ever sent. After this
 * response the server keeps just the SHA-256 of it, so a lost secret cannot be
 * recovered, only replaced by a new key.
 */
public record CreatedApiKeyResponse(UUID id, String keyId, String name, String secret, Instant createdAt) {

	@Override
	public String toString() {
		return "CreatedApiKeyResponse[id=" + id + ", keyId=" + keyId + ", secret=***]";
	}

}
