package com.payforge.payment;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.NotNull;

/**
 * @param lockTimeout how long a request waits for another request that holds the same
 * payment row locked, before giving up with 409 payment_busy. Short on purpose: a
 * payment's critical section is a few SQL statements, so a long wait means something
 * is wrong, and waiting threads hold connections from a small pool.
 * @param pendingAfter a payment waiting for the bank this long is asked about by the resolver job
 */
@ConfigurationProperties(prefix = "payforge.payment")
@Validated
public record PaymentProperties(@NotNull @DefaultValue("3s") Duration lockTimeout,
		@NotNull @DefaultValue("30s") Duration pendingAfter) {
}
