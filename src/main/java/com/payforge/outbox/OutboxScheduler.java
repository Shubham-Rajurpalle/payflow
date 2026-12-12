package com.payforge.outbox;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/** Runs the relay on a timer. Off in tests; tests call the relay directly. */
@Component
@ConditionalOnProperty(name = "payforge.scheduling.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
class OutboxScheduler {

	private final OutboxRelay relay;

	// fixedDelay (not fixedRate): the next run starts 500 ms AFTER the previous one ended,
	// so runs never overlap inside one instance.
	@Scheduled(fixedDelayString = "PT0.5S", initialDelayString = "PT5S")
	void relay() {
		try {
			relay.publishAll();
		}
		catch (RuntimeException ex) {
			// Kafka or the database is down: nothing is lost, rows stay PENDING. Try again next tick.
			log.warn("Outbox relay run failed: {}", ex.toString());
		}
	}

}
