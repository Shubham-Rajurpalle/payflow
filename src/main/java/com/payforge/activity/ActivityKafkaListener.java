package com.payforge.activity;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

/**
 * Connects the Kafka topic to the activity consumer. Only exists when the transport is Kafka; with the in-process
 * transport the relay calls the consumer directly.
 *
 * The group id names this consumer's position in the topic; the webhook dispatcher uses another group and so
 * receives every event independently.
 */
@Component
@ConditionalOnProperty(name = "payforge.outbox.transport", havingValue = "kafka", matchIfMissing = true)
@RequiredArgsConstructor
class ActivityKafkaListener {

	private final ActivityConsumer consumer;

	@KafkaListener(topics = "${payforge.outbox.topic:payforge.payment-events}", groupId = ActivityConsumer.CONSUMER)
	void on(String message) {
		consumer.handle(message);
	}

}
