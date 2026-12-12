package com.payforge.observability;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.HistogramSnapshot;
import lombok.RequiredArgsConstructor;

/**
 * A small JSON digest of the metrics, for the dashboard page, read straight from the meter registry. Only registered
 * when {@code payforge.metrics.summary-enabled=true} (dev, test, demo): these numbers cover every merchant, so a
 * production deployment shows them in Grafana, behind the metrics token, not to each logged-in merchant.
 */
@RestController
@RequestMapping("/api/v1/ops/metrics")
@ConditionalOnProperty(name = "payforge.metrics.summary-enabled", havingValue = "true")
@RequiredArgsConstructor
class OpsMetricsController {

	record Summary(Map<String, Double> paymentsCreated, Latency captureLatency, Map<String, Double> webhookDeliveries,
			double outboxPending, double outboxLagSeconds, String circuit) {
	}

	record Latency(long count, double meanMillis, double p95Millis, double maxMillis) {
	}

	private final MeterRegistry registry;

	@GetMapping
	Summary summary() {
		Map<String, Double> created = new LinkedHashMap<>();
		registry.find("payments.initiated").counters()
			.forEach(c -> created.put(c.getId().getTag("status"), c.count()));
		Map<String, Double> webhooks = new LinkedHashMap<>();
		registry.find("webhook.deliveries").counters()
			.forEach(c -> webhooks.put(c.getId().getTag("result"), c.count()));
		return new Summary(created, latency(), webhooks, gauge("outbox.events.pending"), gauge("outbox.lag.seconds"),
				circuitName((int) gauge("acquirer.circuit.state")));
	}

	private Latency latency() {
		long count = 0;
		double totalMs = 0;
		double max = 0;
		double p95 = 0;
		for (Timer timer : registry.find("payments.capture.duration").timers()) {
			HistogramSnapshot snapshot = timer.takeSnapshot();
			count += timer.count();
			totalMs += timer.totalTime(TimeUnit.MILLISECONDS);
			max = Math.max(max, timer.max(TimeUnit.MILLISECONDS));
			for (var value : snapshot.percentileValues()) {
				if (value.percentile() == 0.95) {
					p95 = Math.max(p95, value.value(TimeUnit.MILLISECONDS));
				}
			}
		}
		return new Latency(count, count == 0 ? 0 : totalMs / count, p95, max);
	}

	private double gauge(String name) {
		Gauge g = registry.find(name).gauge();
		return g == null || Double.isNaN(g.value()) ? 0 : g.value();
	}

	private static String circuitName(int code) {
		return switch (code) {
			case 0 -> "CLOSED";
			case 1 -> "HALF_OPEN";
			default -> "OPEN";
		};
	}

}
