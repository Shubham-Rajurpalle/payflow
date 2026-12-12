package com.payforge.webhook;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.payforge.auth.MerchantPrincipal;
import com.payforge.webhook.WebhookStore.Delivery;
import com.payforge.webhook.WebhookStore.Endpoint;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
class WebhookController {

	record CreateEndpointRequest(@NotBlank @Size(max = 2048) String url, @Size(max = 200) String description,
			@Size(max = 20) List<@Size(max = 50) String> eventTypes) {
	}

	record EndpointResponse(UUID id, String url, String description, List<String> eventTypes, boolean active,
			Instant createdAt) {

		static EndpointResponse from(Endpoint e) {
			return new EndpointResponse(e.id(), e.url(), e.description(), List.of(e.eventTypes().split(",")), e.active(),
					e.createdAt());
		}

	}

	/** The secret appears in this response and nowhere else, ever again. */
	record CreatedEndpointResponse(UUID id, String url, String description, List<String> eventTypes, boolean active,
			Instant createdAt, String secret) {
	}

	record DeliveryResponse(UUID id, UUID endpointId, UUID eventId, String eventType, String status, int attempts,
			Instant nextAttemptAt, Integer lastStatusCode, String lastError, Instant createdAt, Instant deliveredAt) {

		static DeliveryResponse from(Delivery d) {
			return new DeliveryResponse(d.id(), d.endpointId(), d.eventId(), d.eventType(), d.status(), d.attempts(),
					d.nextAttemptAt(), d.lastStatusCode(), d.lastError(), d.createdAt(), d.deliveredAt());
		}

	}

	private final WebhookService webhooks;

	@PostMapping("/webhook-endpoints")
	@ResponseStatus(HttpStatus.CREATED)
	CreatedEndpointResponse create(@AuthenticationPrincipal MerchantPrincipal principal,
			@Valid @RequestBody CreateEndpointRequest request) {
		WebhookService.Created created = webhooks.register(principal.merchantId(), request.url(), request.description(),
				request.eventTypes());
		Endpoint e = created.endpoint();
		return new CreatedEndpointResponse(e.id(), e.url(), e.description(), List.of(e.eventTypes().split(",")),
				e.active(), e.createdAt(), created.secret());
	}

	@GetMapping("/webhook-endpoints")
	List<EndpointResponse> list(@AuthenticationPrincipal MerchantPrincipal principal) {
		return webhooks.list(principal.merchantId()).stream().map(EndpointResponse::from).toList();
	}

	@DeleteMapping("/webhook-endpoints/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	void delete(@AuthenticationPrincipal MerchantPrincipal principal, @PathVariable UUID id) {
		webhooks.delete(principal.merchantId(), id);
	}

	@PostMapping("/webhook-endpoints/{id}/test")
	@ResponseStatus(HttpStatus.ACCEPTED)
	DeliveryResponse test(@AuthenticationPrincipal MerchantPrincipal principal, @PathVariable UUID id) {
		return DeliveryResponse.from(webhooks.sendTest(principal.merchantId(), id));
	}

	@GetMapping("/webhook-deliveries")
	List<DeliveryResponse> deliveries(@AuthenticationPrincipal MerchantPrincipal principal,
			@RequestParam(required = false) String status, @RequestParam(defaultValue = "30") int limit) {
		return webhooks.deliveries(principal.merchantId(), status, limit).stream().map(DeliveryResponse::from).toList();
	}

	@PostMapping("/webhook-deliveries/{id}/replay")
	@ResponseStatus(HttpStatus.ACCEPTED)
	DeliveryResponse replay(@AuthenticationPrincipal MerchantPrincipal principal, @PathVariable UUID id) {
		return DeliveryResponse.from(webhooks.replay(principal.merchantId(), id));
	}

}
