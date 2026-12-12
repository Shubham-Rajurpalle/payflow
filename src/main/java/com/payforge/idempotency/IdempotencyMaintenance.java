package com.payforge.idempotency;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Background housekeeping: finish keys stuck in PROCESSING, delete keys past their TTL.
 *
 * Switched off in tests (payforge.scheduling.enabled=false) so a background thread
 * never races with a test; the tests call the same methods directly.
 */
@Component
@ConditionalOnProperty(name = "payforge.scheduling.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
class IdempotencyMaintenance {

	private final IdempotencyService idempotency;

	@Scheduled(fixedDelayString = "PT1M", initialDelayString = "PT1M")
	void recoverStuckKeys() {
		int resolved = idempotency.recoverStuck();
		if (resolved > 0) {
			log.info("Resolved {} stuck idempotency keys", resolved);
		}
	}

	@Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT5M")
	void deleteExpiredKeys() {
		int deleted = idempotency.deleteExpired();
		if (deleted > 0) {
			log.info("Deleted {} expired idempotency keys", deleted);
		}
	}

}
