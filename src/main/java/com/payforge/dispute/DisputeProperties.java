package com.payforge.dispute;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.NotNull;

/**
 * @param respondWithin how long the merchant has, from the bank's notification, to submit evidence; after that
 * the dispute is lost automatically
 */
@ConfigurationProperties(prefix = "payforge.dispute")
@Validated
public record DisputeProperties(@NotNull @DefaultValue("7d") Duration respondWithin) {
}
