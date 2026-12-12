package com.payforge.acquirer;

import java.time.Duration;
import java.util.Map;

import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.payforge.common.error.ValidationException;

import lombok.RequiredArgsConstructor;

/**
 * Shows the state of the bank connection, and (dev and demo only) lets you make the pretend bank
 * misbehave so the circuit breaker and the resolver can be watched working.
 */
@RestController
@RequestMapping("/api/v1/acquirer")
@RequiredArgsConstructor
class AcquirerStatusController {

	private final ResilientAcquirerClient client;

	@GetMapping("/status")
	ResilientAcquirerClient.Health status() {
		return client.health();
	}

	/** Not registered at all in production: a separate nested bean with its own profile. */
	@Profile({ "dev", "demo" })
	@RestController
	@RequestMapping("/api/v1/dev/acquirer")
	@RequiredArgsConstructor
	static class Simulator {

		record Mode(String mode) {
		}

		private final FakeAcquirer fake;

		@PostMapping("/mode")
		Map<String, String> setMode(@RequestBody Mode request) {
			switch (request.mode() == null ? "" : request.mode()) {
				case "HEALTHY" -> set(Duration.ofMillis(300), 0, 0);
				case "SLOW" -> set(Duration.ofSeconds(8), 0, 0); // longer than the 5 s limit: timeouts
				case "DOWN" -> set(Duration.ZERO, 1, 0); // nothing reaches the bank
				case "LOST_ANSWERS" -> set(Duration.ofMillis(300), 0, 1); // bank acts, answer is lost
				default -> throw new ValidationException("invalid_mode", "mode must be HEALTHY, SLOW, DOWN or LOST_ANSWERS");
			}
			return Map.of("mode", request.mode());
		}

		private void set(Duration latency, double failureRate, double timeoutRate) {
			fake.setLatency(latency);
			fake.setFailureRate(failureRate);
			fake.setTimeoutRate(timeoutRate);
		}

	}

}
