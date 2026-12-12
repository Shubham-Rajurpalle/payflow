package com.payforge.payment;

import java.util.List;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.payforge.auth.MerchantPrincipal;
import com.payforge.common.web.PageResponse;
import com.payforge.idempotency.IdempotencyService;
import com.payforge.idempotency.Reply;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import tools.jackson.databind.JsonNode;

/**
 * The payments API. The controller translates HTTP to service calls and back; it
 * holds no business rules.
 *
 * Status codes: 201 Created / 200 OK when the bank has answered, and 202 Accepted
 * when the request was taken but the bank's answer is not known yet (the body's
 * "status" is then a pending state). A declined card is still 201: the payment was
 * created, and its status is FAILED with a failureReason.
 */
@RestController
@RequestMapping("/api/v1/payments")
@RequiredArgsConstructor
class PaymentController {

	static final String IDEMPOTENCY_KEY = "Idempotency-Key";

	private final PaymentService payments;

	private final IdempotencyService idempotency;

	/**
	 * Every state-changing endpoint below goes through IdempotencyService: the client
	 * must send an Idempotency-Key header, and repeating the request returns the stored
	 * answer instead of doing the work again.
	 *
	 * The status depends on the outcome (201/200 answered, 202 unknown), hence a
	 * Reply(status, body, location) instead of @ResponseStatus.
	 */
	@PostMapping
	ResponseEntity<JsonNode> create(@AuthenticationPrincipal MerchantPrincipal principal,
			@RequestHeader(value = IDEMPOTENCY_KEY, required = false) String key,
			@Valid @RequestBody CreatePaymentRequest request) {
		return idempotency.execute(principal.merchantId(), key, "POST", "/api/v1/payments", request, context -> {
			PaymentResponse payment = payments.create(principal.merchantId(), request, context::bindResource);
			return new Reply(payment.awaitingBank() ? 202 : 201, payment, "/api/v1/payments/" + payment.id());
		});
	}

	@GetMapping("/{id}")
	PaymentResponse get(@AuthenticationPrincipal MerchantPrincipal principal, @PathVariable UUID id) {
		return payments.get(principal.merchantId(), id);
	}

	/**
	 * Newest first. {@code status} filters; {@code cursor} is the nextCursor of the
	 * previous page; {@code limit} is capped so one request cannot ask for a million rows.
	 */
	@GetMapping
	PageResponse<PaymentResponse> list(@AuthenticationPrincipal MerchantPrincipal principal,
			@RequestParam(required = false) PaymentStatus status, @RequestParam(required = false) String cursor,
			@RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit) {
		return payments.list(principal.merchantId(), status, cursor, limit);
	}

	// Actions on a payment are POSTs to a sub-path ("/capture"), not a PATCH of the status
	// field: the client asks for something to happen, it does not get to write the state.
	@PostMapping("/{id}/capture")
	ResponseEntity<JsonNode> capture(@AuthenticationPrincipal MerchantPrincipal principal,
			@RequestHeader(value = IDEMPOTENCY_KEY, required = false) String key, @PathVariable UUID id) {
		return idempotency.execute(principal.merchantId(), key, "POST", "/api/v1/payments/" + id + "/capture", null,
				context -> {
					context.bindResource(id);
					return okOrAccepted(payments.capture(principal.merchantId(), id));
				});
	}

	@PostMapping("/{id}/void")
	ResponseEntity<JsonNode> voidPayment(@AuthenticationPrincipal MerchantPrincipal principal,
			@RequestHeader(value = IDEMPOTENCY_KEY, required = false) String key, @PathVariable UUID id) {
		return idempotency.execute(principal.merchantId(), key, "POST", "/api/v1/payments/" + id + "/void", null,
				context -> {
					context.bindResource(id);
					return okOrAccepted(payments.voidPayment(principal.merchantId(), id));
				});
	}

	@PostMapping("/{id}/refunds")
	ResponseEntity<JsonNode> refund(@AuthenticationPrincipal MerchantPrincipal principal,
			@RequestHeader(value = IDEMPOTENCY_KEY, required = false) String key, @PathVariable UUID id,
			@Valid @RequestBody RefundRequest request) {
		return idempotency.execute(principal.merchantId(), key, "POST", "/api/v1/payments/" + id + "/refunds",
				request, context -> {
					context.bindResource(id);
					RefundResponse refund = payments.refund(principal.merchantId(), id, request);
					return new Reply(refund.status() == RefundStatus.PENDING ? 202 : 201, refund);
				});
	}

	@GetMapping("/{id}/refunds")
	List<RefundResponse> refunds(@AuthenticationPrincipal MerchantPrincipal principal, @PathVariable UUID id) {
		return payments.refundsOf(principal.merchantId(), id);
	}

	@GetMapping("/{id}/history")
	List<PaymentEventResponse> history(@AuthenticationPrincipal MerchantPrincipal principal, @PathVariable UUID id) {
		return payments.history(principal.merchantId(), id);
	}

	private static Reply okOrAccepted(PaymentResponse payment) {
		return new Reply(payment.awaitingBank() ? 202 : 200, payment);
	}

}
