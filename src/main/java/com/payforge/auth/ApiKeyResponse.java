package com.payforge.auth;

import java.time.Instant;
import java.util.UUID;

/** An API key as shown in lists. There is no secret here: we do not have it, only its hash. */
public record ApiKeyResponse(UUID id, String keyId, String name, Instant createdAt, Instant lastUsedAt,
		Instant revokedAt) {

	static ApiKeyResponse from(ApiKey key) {
		return new ApiKeyResponse(key.getId(), key.getKeyId(), key.getName(), key.getCreatedAt(),
				key.getLastUsedAt(), key.getRevokedAt());
	}

}
