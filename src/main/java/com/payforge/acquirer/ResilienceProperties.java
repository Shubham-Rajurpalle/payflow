package com.payforge.acquirer;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * Protection around every call to the bank ({@code payforge.acquirer.resilience.*}).
 *
 * @param timeout how long we wait for an answer before giving up: an UNKNOWN outcome, never a failure
 * @param retryAttempts total tries when the request provably never reached the bank
 * @param retryWait pause between those tries
 * @param windowSize the circuit breaker looks at this many most recent calls
 * @param minimumCalls ...but judges only after this many have been seen
 * @param failureRatePercent open the circuit when at least this share of the window failed
 * @param openFor how long the circuit stays open (every call refused at once) before testing the bank again
 * @param halfOpenCalls how many trial calls are let through to test it
 * @param maxConcurrentCalls the bulkhead: at most this many bank calls at the same time
 */
@ConfigurationProperties(prefix = "payforge.acquirer.resilience")
@Validated
public record ResilienceProperties(@NotNull @DefaultValue("5s") Duration timeout,
		@Min(1) @DefaultValue("3") int retryAttempts, @NotNull @DefaultValue("200ms") Duration retryWait,
		@Min(2) @DefaultValue("20") int windowSize, @Min(1) @DefaultValue("10") int minimumCalls,
		@Min(1) @DefaultValue("50") int failureRatePercent, @NotNull @DefaultValue("30s") Duration openFor,
		@Min(1) @DefaultValue("3") int halfOpenCalls, @Min(1) @DefaultValue("20") int maxConcurrentCalls) {
}
