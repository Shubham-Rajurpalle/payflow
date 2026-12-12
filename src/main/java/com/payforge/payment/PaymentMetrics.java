package com.payforge.payment;

import java.time.Duration;

import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;

/**
 * The business numbers an operator watches. Labels are small fixed sets (a status, an outcome): a label with an
 * unbounded value (a merchant id, a payment id) would create a new time series per value and bring the metrics
 * system down. Never put an id in a label.
 */
@Component
@RequiredArgsConstructor
class PaymentMetrics {

	private final MeterRegistry registry;

	/**
	 * Named "initiated", not "created": the Prometheus client reserves the suffix _created (a counter's creation time)
	 * and silently exports payments.created as plain payments_total.
	 *
	 * One more payment, counted by the status its creation ended in (AUTHORIZED, FAILED, REQUIRES_ACTION, PROCESSING).
	 */
	void created(PaymentStatus status) {
		Counter.builder("payments.initiated")
			.description("Payments created, by the status the request ended in")
			.tag("status", status.name())
			.register(registry)
			.increment();
	}

	Timer.Sample startCapture() {
		return Timer.start(registry);
	}

	/** @param outcome captured, pending (the bank did not answer: outcome unknown), declined or error */
	void captureFinished(Timer.Sample sample, String outcome) {
		sample.stop(Timer.builder("payments.capture.duration")
			.description("Time to capture a payment, including the bank call")
			.tag("outcome", outcome)
			.publishPercentileHistogram()
			.publishPercentiles(0.5, 0.95)
			.minimumExpectedValue(Duration.ofMillis(10))
			.maximumExpectedValue(Duration.ofSeconds(30))
			.register(registry));
	}

}
