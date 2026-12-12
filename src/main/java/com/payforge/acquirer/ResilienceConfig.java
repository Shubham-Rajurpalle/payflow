package com.payforge.acquirer;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;

/**
 * Puts the protection in front of whatever bank client exists. {@code @Primary} means "when someone
 * asks for an AcquirerClient, give them this one": PaymentService is never aware of the wrapping.
 */
@Configuration
class ResilienceConfig {

	@Bean
	@Primary
	ResilientAcquirerClient resilientAcquirer(@Qualifier("fakeAcquirer") AcquirerClient bank,
			ResilienceProperties properties) {
		return new ResilientAcquirerClient(bank, properties);
	}

	/** The breaker as numbers: 0 closed (healthy), 1 half-open (probing), 2 open (the bank is being left alone). */
	@Bean
	MeterBinder acquirerCircuitMetrics(ResilientAcquirerClient client) {
		return registry -> {
			Gauge.builder("acquirer.circuit.state", client, c -> switch (c.health().circuit()) {
				case "OPEN", "FORCED_OPEN" -> 2;
				case "HALF_OPEN" -> 1;
				default -> 0;
			}).description("Bank circuit breaker: 0 closed, 1 half-open, 2 open").register(registry);
			Gauge.builder("acquirer.circuit.failure.rate", client, c -> c.health().failureRatePercent())
				.description("Percent of recent bank calls that failed")
				.register(registry);
			FunctionCounter.builder("acquirer.calls.refused", client, c -> c.health().refusedByCircuit())
				.description("Bank calls not made because the circuit was open")
				.register(registry);
		};
	}

}
