package com.payforge.payment;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Component
@ConditionalOnProperty(name = "payforge.scheduling.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
class PendingResolverScheduler {

	private final PendingResolver resolver;

	@Scheduled(fixedDelayString = "PT15S", initialDelayString = "PT30S")
	void run() {
		try {
			int settled = resolver.resolveStuck();
			if (settled > 0) {
				log.info("Settled {} operations whose outcome had been unknown", settled);
			}
		}
		catch (RuntimeException ex) {
			log.warn("Pending resolver run failed: {}", ex.toString());
		}
	}

}
