package com.payforge.fraud;

import java.time.Instant;
import java.util.UUID;

/**
 * One row of fraud_rules. {@code merchantId == null} means the rule applies to every merchant.
 * Unused parameters for the type are null.
 */
public record FraudRule(UUID id, UUID merchantId, RuleType type, Long threshold, Integer windowSeconds,
		String binPrefix, int score, boolean enabled, String description, Instant createdAt) {
}
