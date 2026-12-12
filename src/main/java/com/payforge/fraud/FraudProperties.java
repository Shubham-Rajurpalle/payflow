package com.payforge.fraud;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

/**
 * @param enabled switch the whole check off (the integration tests do, so unrelated tests are not challenged)
 * @param reviewScore a total at or above this asks the cardholder to prove who they are (3-D Secure)
 * @param blockScore a total at or above this refuses the payment outright
 * @param hashSecret key for the card fingerprint (an HMAC). Without a key, a leaked fingerprint could be
 * reversed by trying every card number.
 */
@ConfigurationProperties(prefix = "payforge.fraud")
@Validated
public record FraudProperties(@DefaultValue("true") boolean enabled, @Min(1) @DefaultValue("50") int reviewScore,
		@Min(1) @DefaultValue("100") int blockScore, @NotBlank String hashSecret) {
}
