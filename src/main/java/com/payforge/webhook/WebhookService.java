package com.payforge.webhook;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Service;

import com.payforge.audit.Auditable;
import com.payforge.common.error.ConflictException;
import com.payforge.common.error.NotFoundException;
import com.payforge.common.error.ValidationException;
import com.payforge.webhook.WebhookStore.Delivery;
import com.payforge.webhook.WebhookStore.Endpoint;

import lombok.RequiredArgsConstructor;
import tools.jackson.databind.json.JsonMapper;

/** What merchants do with webhooks: register endpoints, send a test, look at deliveries, replay. */
@Service
@RequiredArgsConstructor
class WebhookService {

	private final WebhookStore store;

	private final UrlGuard urlGuard;

	private final SecretCipher cipher;

	private final WebhookProperties properties;

	private final JsonMapper json;

	private final Clock clock;

	private final SecureRandom random = new SecureRandom();

	record Created(Endpoint endpoint, String secret) {
	}

	@Auditable(value = "WEBHOOK_ENDPOINT_CREATE", resource = "webhook_endpoint", resourceId = "#result.endpoint().id()")
	Created register(UUID merchantId, String url, String description, List<String> eventTypes) {
		urlGuard.validate(url);
		if (store.countEndpoints(merchantId) >= properties.maxEndpointsPerMerchant()) {
			throw new ConflictException("webhook_limit_reached",
					"You can have at most " + properties.maxEndpointsPerMerchant() + " webhook endpoints.");
		}
		String subscription = subscription(eventTypes);
		// whsec_ + 32 random bytes. Shown once; only the encrypted form is stored.
		byte[] raw = new byte[32];
		random.nextBytes(raw);
		String secret = "whsec_" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
		Endpoint endpoint = store.createEndpoint(merchantId, url.trim(), description, subscription,
				cipher.encrypt(secret));
		return new Created(endpoint, secret);
	}

	List<Endpoint> list(UUID merchantId) {
		return store.activeEndpoints(merchantId);
	}

	@Auditable(value = "WEBHOOK_ENDPOINT_DELETE", resource = "webhook_endpoint", resourceId = "#id")
	void delete(UUID merchantId, UUID id) {
		if (!store.deactivate(merchantId, id)) {
			throw new NotFoundException("Webhook endpoint");
		}
	}

	/** Queues a "webhook.test" delivery so a merchant can check their receiver without making a payment. */
	Delivery sendTest(UUID merchantId, UUID endpointId) {
		Endpoint endpoint = store.endpoint(merchantId, endpointId).orElseThrow(() -> new NotFoundException("Webhook endpoint"));
		UUID eventId = UUID.randomUUID();
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("id", eventId);
		body.put("type", WebhookEvents.TEST);
		body.put("createdAt", clock.instant());
		body.put("data", Map.of("message", "This is a test event from PayForge."));
		store.createDelivery(endpoint.id(), merchantId, eventId, WebhookEvents.TEST, json.writeValueAsString(body),
				clock.instant());
		return store.deliveries(merchantId, null, 1).get(0);
	}

	List<Delivery> deliveries(UUID merchantId, String status, int limit) {
		if (status != null && !List.of("PENDING", "DELIVERED", "FAILED", "CANCELLED").contains(status)) {
			throw new ValidationException("invalid_status", "status must be PENDING, DELIVERED, FAILED or CANCELLED");
		}
		return store.deliveries(merchantId, status, Math.max(1, Math.min(limit, 100)));
	}

	@Auditable(value = "WEBHOOK_DELIVERY_REPLAY", resource = "webhook_delivery", resourceId = "#deliveryId")
	Delivery replay(UUID merchantId, UUID deliveryId) {
		Delivery delivery = store.delivery(merchantId, deliveryId).orElseThrow(() -> new NotFoundException("Delivery"));
		if (!store.replay(merchantId, deliveryId, clock.instant())) {
			throw new ConflictException("cannot_replay",
					"Only finished deliveries (DELIVERED or FAILED) of an active endpoint can be replayed; this one is "
							+ delivery.status() + ".");
		}
		return store.delivery(merchantId, deliveryId).orElseThrow();
	}

	private static String subscription(List<String> eventTypes) {
		if (eventTypes == null || eventTypes.isEmpty() || eventTypes.contains("*")) {
			return "*";
		}
		for (String type : eventTypes) {
			if (!WebhookEvents.ALL.contains(type)) {
				throw new ValidationException("invalid_event_type",
						"Unknown event type '" + type + "'. Allowed: " + WebhookEvents.PAYMENT_EVENTS + " or *");
			}
		}
		return String.join(",", eventTypes.stream().distinct().toList());
	}

}
