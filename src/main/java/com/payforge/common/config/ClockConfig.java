package com.payforge.common.config;

import java.time.Clock;
import java.time.Duration;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ClockConfig {

	/**
	 * Code asks this bean for the time instead of calling {@code Instant.now()}.
	 * A test can then swap in a fixed clock, which matters later for token expiry,
	 * idempotency-key expiry and webhook timestamp windows.
	 *
	 * The clock ticks in microseconds because that is what PostgreSQL stores. Java can
	 * measure finer than that, and a value with extra digits would come back from the
	 * database slightly different from what was saved, which breaks equality checks.
	 */
	@Bean
	Clock clock() {
		return Clock.tick(Clock.systemUTC(), Duration.ofNanos(1_000));
	}

}
