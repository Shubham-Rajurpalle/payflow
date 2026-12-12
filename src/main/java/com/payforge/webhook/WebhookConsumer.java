package com.payforge.webhook;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.payforge.outbox.ProcessedEvents;
import com.payforge.webhook.WebhookStore.Endpoint;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Second consumer of the payment events (own group = it receives every event independently of the
 * activity feed). For each event it creates one PENDING delivery per matching endpoint. It does NOT
 * send anything: sending is the dispatcher's job, so a slow merchant server can never hold up Kafka consumption.
 *
 * Idempotent twice over: processed_events (same pattern as every consumer) and the unique
 * (endpoint_id, event_id) constraint on deliveries.
 */
@Component
@RequiredArgsConstructor
@Slf4j
class WebhookConsumer {

	static final String CONSUMER = "webhook-dispatcher";

	private final ProcessedEvents processed;

	private final WebhookStore store;

	private final JsonMapper json;

	private final Clock clock;

	@KafkaListener(topics = "${payforge.outbox.topic:payforge.payment-events}", groupId = CONSUMER)
	@Transactional
	void on(String message) {
		JsonNode event = json.readTree(message);
		UUID eventId = UUID.fromString(event.get("id").asString());
		if (!processed.firstTime(CONSUMER, eventId)) {
			return;
		}
		UUID merchantId = UUID.fromString(event.get("merchantId").asString());
		String type = event.get("type").asString();
		// What the merchant receives: no internal merchant id, same event id as on Kafka.
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("id", eventId);
		body.put("type", type);
		body.put("createdAt", event.get("createdAt"));
		body.put("data", event.get("data"));
		String text = json.writeValueAsString(body);
		for (Endpoint endpoint : store.activeEndpoints(merchantId)) {
			if (endpoint.subscribesTo(type)) {
				store.createDelivery(endpoint.id(), merchantId, eventId, type, text, clock.instant());
			}
		}
	}

}
