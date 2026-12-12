package com.payforge.ratelimit;

import java.time.Duration;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;

/**
 * @param plans bucket per plan: PRO is 100 burst, refilled at 50 per second
 * @param authPerIp the bucket for login/signup/refresh, one per client IP address
 * @param apiOnRedisError what the merchant API does when Redis cannot be reached (see ADR 006)
 * @param authOnRedisError the same for the credential endpoints
 * @param planCacheTtl how long a merchant's plan is remembered before it is read again
 */
@ConfigurationProperties(prefix = "payforge.ratelimit")
@Validated
public record RateLimitProperties(@NotEmpty Map<Plan, @Valid Limit> plans, @NotNull @Valid Limit authPerIp,
		@NotNull @DefaultValue("OPEN") FailMode apiOnRedisError,
		@NotNull @DefaultValue("CLOSED") FailMode authOnRedisError,
		@NotNull @DefaultValue("30s") Duration planCacheTtl) {

	public record Limit(@Min(1) int capacity, @DecimalMin(value = "0.0001") double refillPerSecond) {
	}

	public enum FailMode {

		/** Let the request through (availability first). */
		OPEN,

		/** Refuse the request with 503 (protection first). */
		CLOSED

	}

}
