package com.payforge.webhook;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

/** Kafka entry point of the webhook consumer (group "webhook-dispatcher"); absent with the in-process transport. */
@Component
@ConditionalOnProperty(name = "payforge.outbox.transport", havingValue = "kafka", matchIfMissing = true)
@RequiredArgsConstructor
class WebhookKafkaListener {

	private final WebhookConsumer consumer;

	@KafkaListener(topics = "${payforge.outbox.topic:payforge.payment-events}", groupId = WebhookConsumer.CONSUMER)
	void on(String message) {
		consumer.handle(message);
	}

}
