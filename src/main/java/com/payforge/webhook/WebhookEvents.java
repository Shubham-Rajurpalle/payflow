package com.payforge.webhook;

import java.util.List;
import java.util.Set;

/** The event types a merchant can subscribe to. */
final class WebhookEvents {

	static final String TEST = "webhook.test";

	static final List<String> PAYMENT_EVENTS = List.of("payment.requires_action", "payment.authorized", "payment.failed", "payment.captured",
			"payment.voided", "payment.settled", "payment.disputed", "payment.dispute_won", "payment.dispute_lost", "refund.succeeded", "refund.failed");

	static final Set<String> ALL = Set.copyOf(PAYMENT_EVENTS);

	private WebhookEvents() {
	}

}
