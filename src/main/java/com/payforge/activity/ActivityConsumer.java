package com.payforge.activity;

import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.payforge.outbox.EventHandler;
import com.payforge.outbox.ProcessedEvents;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The "dashboard notifier": turns payment events into rows of a per-merchant activity feed.
 * It exists mainly to show the pattern every consumer follows (webhooks do the same in Phase 7):
 * Kafka may deliver a message twice, so de-duplicate by event id inside the same transaction as the effect.
 */
@Component
@RequiredArgsConstructor
@Slf4j
class ActivityConsumer implements EventHandler {

	static final String CONSUMER = "dashboard-notifier";

	private final ProcessedEvents processed;

	private final JdbcTemplate jdbc;

	private final JsonMapper json;

	@Override
	@Transactional
	public void handle(String message) {
		JsonNode event = json.readTree(message);
		UUID eventId = UUID.fromString(event.get("id").asString());
		if (!processed.firstTime(CONSUMER, eventId)) {
			log.debug("Event {} already handled, skipping", eventId);
			return;
		}
		JsonNode payment = event.get("data").get("payment");
		String type = event.get("type").asString();
		jdbc.update("""
				INSERT INTO merchant_activity (id, merchant_id, payment_id, event_type, summary)
				VALUES (uuidv7(), ?, ?, ?, ?)
				""", UUID.fromString(event.get("merchantId").asString()), UUID.fromString(payment.get("id").asString()),
				type, summary(type, event.get("data")));
	}

	private static String summary(String type, JsonNode data) {
		JsonNode payment = data.get("payment");
		long amount = type.startsWith("refund") && data.hasNonNull("refund") ? data.get("refund").get("amountPaise").asLong()
				: payment.get("amountPaise").asLong();
		String money = "₹" + String.format("%,.2f", amount / 100.0);
		return switch (type) {
			case "payment.requires_action" -> money + " waiting for 3-D Secure";
			case "payment.authorized" -> money + " authorized";
			case "payment.captured" -> money + " captured";
			case "payment.settled" -> money + " paid out by the bank";
			case "payment.disputed" -> money + " disputed by the cardholder";
			case "payment.dispute_won" -> money + " dispute won";
			case "payment.dispute_lost" -> money + " dispute lost: money taken back";
			case "payment.voided" -> money + " voided";
			case "payment.failed" -> money + " failed" + reason(payment);
			case "refund.succeeded" -> money + " refunded";
			case "refund.failed" -> money + " refund refused";
			default -> type;
		};
	}

	private static String reason(JsonNode payment) {
		return payment.hasNonNull("failureReason") ? " (" + payment.get("failureReason").asString() + ")" : "";
	}

}
