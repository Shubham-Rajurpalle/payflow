package com.payforge.live;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.payforge.outbox.EventHandler;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Turns a payment event into a tiny "something changed" message for the browsers of that merchant.
 *
 * Deliberately only the type, the payment id and the new status: the page refreshes through the normal, authorized API
 * calls, so this stream can never leak more than the page could already read, and a missed message costs nothing.
 *
 * Best effort: any failure is swallowed. A live notification must never make the outbox retry an event, which would
 * delay the webhooks and the activity feed behind it. Receiving the same event twice only refreshes twice (no
 * processed_events bookkeeping needed).
 */
@Component
@RequiredArgsConstructor
@Slf4j
class LiveEventHandler implements EventHandler {

	private final LiveHub hub;

	private final JsonMapper json;

	@Override
	public void handle(String message) {
		try {
			JsonNode event = json.readTree(message);
			JsonNode payment = event.path("data").path("payment");
			if (payment.isMissingNode()) {
				return;
			}
			Map<String, Object> out = new LinkedHashMap<>();
			out.put("type", event.get("type").asString());
			out.put("paymentId", payment.get("id").asString());
			out.put("status", payment.path("status").asString(""));
			hub.publish(UUID.fromString(event.get("merchantId").asString()), json.writeValueAsString(out));
		}
		catch (RuntimeException ex) {
			log.debug("Live update skipped: {}", ex.toString());
		}
	}

}
