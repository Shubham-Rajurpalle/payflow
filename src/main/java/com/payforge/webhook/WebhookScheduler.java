package com.payforge.webhook;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Component
@ConditionalOnProperty(name = "payforge.scheduling.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
class WebhookScheduler {

	private final WebhookDispatcher dispatcher;

	@Scheduled(fixedDelayString = "PT1S", initialDelayString = "PT5S")
	void dispatch() {
		try {
			dispatcher.dispatchDue();
		}
		catch (RuntimeException ex) {
			log.warn("Webhook dispatch run failed: {}", ex.toString());
		}
	}

}
