package com.payforge.outbox;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/**
 * @param topic the Kafka topic every payment event goes to
 * @param batchSize rows claimed per relay run
 * @param maxAttempts after this many failed publishes an event becomes FAILED (poison) and an error is logged
 * @param backoffBase wait before the 2nd attempt; doubles each time, capped at 5 minutes
 * @param sendTimeout how long to wait for the broker's acknowledgement of one message
 */
@ConfigurationProperties(prefix = "payforge.outbox")
@Validated
public record OutboxProperties(@NotBlank @DefaultValue("payforge.payment-events") String topic,
		@Min(1) @DefaultValue("100") int batchSize, @Min(1) @DefaultValue("10") int maxAttempts,
		@NotNull @DefaultValue("1s") Duration backoffBase, @NotNull @DefaultValue("10s") Duration sendTimeout) {
}
