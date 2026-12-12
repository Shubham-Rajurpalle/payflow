package com.payforge.observability;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param token the secret a scraper (Prometheus) must send in the {@code X-Metrics-Token} header to read
 * /actuator/prometheus. Empty = nobody can: metrics describe the whole system, not one merchant, so they are never
 * open by default.
 * @param summaryEnabled expose {@code GET /api/v1/ops/metrics} (a small JSON digest for the dashboard); off by default
 * for the same reason, on in dev, test and demo
 */
@ConfigurationProperties(prefix = "payforge.metrics")
public record MetricsProperties(@DefaultValue("") String token, @DefaultValue("false") boolean summaryEnabled) {
}
