package com.payforge.dispute;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/** Every 15 minutes: disputes the merchant never answered are lost (the bank would rule against us anyway). */
@Component
@ConditionalOnProperty(name = "payforge.scheduling.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
class DisputeScheduler {

	private final DisputeService disputes;

	@Scheduled(cron = "${payforge.dispute.cron:0 */15 * * * *}", zone = "UTC")
	void expire() {
		int expired = disputes.expireOverdue();
		if (expired > 0) {
			log.info("{} dispute(s) lost: no evidence before respond_by", expired);
		}
	}

}
