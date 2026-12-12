package com.payforge.live;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

/**
 * Connects the Kafka topic to the live hub. Every instance needs EVERY event (the browser may be connected to any of
 * them), so each gets its own consumer group (random per start) and reads only new events: this is a broadcast, unlike
 * the activity feed and webhooks, where all instances share one group so each event is handled once.
 */
@Component
@ConditionalOnProperty(name = "payforge.outbox.transport", havingValue = "kafka", matchIfMissing = true)
@RequiredArgsConstructor
class LiveKafkaListener {

	private final LiveEventHandler handler;

	@KafkaListener(topics = "${payforge.outbox.topic:payforge.payment-events}", groupId = "live-${random.uuid}",
			properties = "auto.offset.reset=latest")
	void on(String message) {
		handler.handle(message);
	}

}
