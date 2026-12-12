package com.payforge.threeds;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Component
@ConditionalOnProperty(name = "payforge.scheduling.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
class ThreeDsScheduler {

	private final ChallengeCoordinator coordinator;

	@Scheduled(fixedDelayString = "PT30S", initialDelayString = "PT45S")
	void run() {
		try {
			int settled = coordinator.reconcile();
			if (settled > 0) {
				log.info("Settled {} finished or expired 3-D Secure challenges", settled);
			}
		}
		catch (RuntimeException ex) {
			log.warn("3-D Secure reconcile run failed: {}", ex.toString());
		}
	}

}
