package com.payforge.outbox;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

@Component
@ConditionalOnProperty(name = "payforge.outbox.transport", havingValue = "kafka", matchIfMissing = true)
@RequiredArgsConstructor
class KafkaEventTransport implements EventTransport {

	private final KafkaTemplate<String, String> kafka;

	private final OutboxProperties properties;

	@Override
	public void send(String key, String eventId, String eventType, String message) throws Exception {
		ProducerRecord<String, String> record = new ProducerRecord<>(properties.topic(), key, message);
		// Also as headers, so a consumer can route or de-duplicate without parsing the body.
		record.headers().add("event-id", eventId.getBytes(StandardCharsets.UTF_8));
		record.headers().add("event-type", eventType.getBytes(StandardCharsets.UTF_8));
		// Wait for the acknowledgement (acks=all): "sent" is not "stored".
		kafka.send(record).get(properties.sendTimeout().toMillis(), TimeUnit.MILLISECONDS);
	}

}
