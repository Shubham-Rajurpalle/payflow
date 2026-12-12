package com.payforge.outbox;

import java.time.Duration;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import lombok.RequiredArgsConstructor;

/**
 * "How far behind is event publishing?": the number of events waiting and the age of the oldest. A rising lag
 * means the relay or Kafka is stuck, which is exactly what an alert should fire on.
 *
 * The gauges read the database when scraped; one query feeds both, cached for 5 s so frequent scrapes cost nothing.
 * The query uses the partial index on PENDING rows, so it stays cheap however many published rows pile up.
 */
@Component
@RequiredArgsConstructor
class OutboxMetrics implements MeterBinder {

	private static final long CACHE_MILLIS = Duration.ofSeconds(5).toMillis();

	private record Snapshot(double pending, double lagSeconds, long takenAt) {
	}

	private final JdbcTemplate jdbc;

	private volatile Snapshot cached = new Snapshot(0, 0, 0);

	@Override
	public void bindTo(MeterRegistry registry) {
		Gauge.builder("outbox.events.pending", this, m -> m.snapshot().pending())
			.description("Events committed but not yet published")
			.register(registry);
		Gauge.builder("outbox.lag.seconds", this, m -> m.snapshot().lagSeconds())
			.description("Age of the oldest event not yet published")
			.baseUnit("seconds")
			.register(registry);
	}

	private Snapshot snapshot() {
		Snapshot current = cached;
		long now = System.currentTimeMillis();
		if (now - current.takenAt() < CACHE_MILLIS) {
			return current;
		}
		Snapshot fresh = jdbc.queryForObject("""
				SELECT count(*) AS pending, coalesce(extract(epoch FROM now() - min(created_at)), 0) AS lag
				FROM outbox_events WHERE status = 'PENDING'
				""", (rs, n) -> new Snapshot(rs.getDouble("pending"), rs.getDouble("lag"), now));
		cached = fresh;
		return fresh;
	}

}
