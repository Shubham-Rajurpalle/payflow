package com.payforge.acquirer;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

/**
 * Knobs for the fake bank ({@code payforge.acquirer.fake.*}).
 *
 * @param latency how long every call takes (a real bank needs 100 ms to several seconds)
 * @param failureRate share of calls (0.0 to 1.0) that fail before reaching the bank
 * @param timeoutRate share of calls whose answer is lost after the bank processed them
 * @param settlementAnomalies the daily settlement file contains a short payment, a missing line and an unknown line
 */
@ConfigurationProperties(prefix = "payforge.acquirer.fake")
@Validated
public record FakeAcquirerProperties(@NotNull @DefaultValue("0ms") Duration latency,
		@DecimalMin("0.0") @DecimalMax("1.0") @DefaultValue("0") double failureRate,
		@DecimalMin("0.0") @DecimalMax("1.0") @DefaultValue("0") double timeoutRate,
		@DefaultValue("true") boolean settlementAnomalies) {
}
