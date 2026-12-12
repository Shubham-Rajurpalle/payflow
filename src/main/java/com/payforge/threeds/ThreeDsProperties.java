package com.payforge.threeds;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/**
 * @param ttl how long the customer has to finish the challenge before the payment fails
 * @param maxAttempts wrong codes allowed before the challenge fails
 * @param cardKey base64 of 32 random bytes: encrypts the card while the challenge is open
 * @param showHint put the demo code in the challenge page (dev, demo and tests only)
 * @param recoveryGrace the safety-net job leaves a finished challenge alone for this long, so it does not race
 * the request that is still settling it
 */
@ConfigurationProperties(prefix = "payforge.threeds")
@Validated
public record ThreeDsProperties(@NotNull @DefaultValue("10m") Duration ttl, @Min(1) @DefaultValue("3") int maxAttempts,
		@NotBlank String cardKey, @DefaultValue("false") boolean showHint,
		@NotNull @DefaultValue("30s") Duration recoveryGrace) {
}
