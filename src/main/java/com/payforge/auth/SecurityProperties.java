package com.payforge.auth;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/**
 * Typed view of the {@code payforge.security.*} settings in application.yaml.
 *
 * Spring fills the record from the configuration at startup ("access-token-ttl: 15m"
 * becomes a Duration). {@code @Validated} checks the constraints then, so a missing
 * JWT secret stops the application from starting instead of failing on the first login.
 */
@ConfigurationProperties(prefix = "payforge.security")
@Validated
public record SecurityProperties(@Valid @NotNull Jwt jwt, @NotNull Duration refreshTokenTtl,
		// 4 is the minimum BCrypt accepts; above 14 a single login takes over a second.
		@Min(4) @Max(14) int bcryptStrength, @NotNull List<String> allowedOrigins) {

	public record Jwt(@NotBlank String secret, @NotNull Duration accessTokenTtl) {

		// A record's generated toString() prints every field. This one holds the signing
		// key, so it is overridden: the key must never reach a log line or an error message.
		@Override
		public String toString() {
			return "Jwt[secret=***, accessTokenTtl=" + accessTokenTtl + "]";
		}

	}

}
