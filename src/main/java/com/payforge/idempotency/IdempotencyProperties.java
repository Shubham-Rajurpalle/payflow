package com.payforge.idempotency;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/**
 * @param hashSecret key for the request fingerprint (see IdempotencyService.fingerprint)
 * @param ttl how long a key is remembered
 * @param stuckAfter a PROCESSING key older than this is assumed to belong to a crashed request
 */
@ConfigurationProperties(prefix = "payforge.idempotency")
@Validated
public record IdempotencyProperties(@NotBlank String hashSecret, @NotNull @DefaultValue("24h") Duration ttl,
		@NotNull @DefaultValue("5m") Duration stuckAfter) {

	@Override
	public String toString() {
		return "IdempotencyProperties[hashSecret=***, ttl=" + ttl + ", stuckAfter=" + stuckAfter + "]";
	}

}
