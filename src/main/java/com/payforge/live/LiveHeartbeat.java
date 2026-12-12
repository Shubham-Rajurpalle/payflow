package com.payforge.live;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

@Component
@ConditionalOnProperty(name = "payforge.scheduling.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
class LiveHeartbeat {

	private final LiveHub hub;

	@Scheduled(fixedRate = 20_000)
	void beat() {
		hub.heartbeat();
	}

}
