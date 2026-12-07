package com.payforge.common.config;

import java.time.Clock;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ClockConfig {

	/**
	 * Code asks this bean for the time instead of calling {@code Instant.now()}.
	 * A test can then swap in a fixed clock, which matters later for token expiry,
	 * idempotency-key expiry and webhook timestamp windows.
	 */
	@Bean
	Clock clock() {
		return Clock.systemUTC();
	}

}
