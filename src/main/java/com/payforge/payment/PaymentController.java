package com.payforge.payment;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.payforge.auth.MerchantPrincipal;
import com.payforge.common.web.PageResponse;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;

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

	private final PaymentService payments;

	@PostMapping
	ResponseEntity<PaymentResponse> create(@AuthenticationPrincipal MerchantPrincipal principal,
			@Valid @RequestBody CreatePaymentRequest request) {
		PaymentResponse payment = payments.create(principal.merchantId(), request);
		// ResponseEntity instead of @ResponseStatus because the status depends on the outcome,
		// and to add the Location header: where the new resource can be fetched.
		return ResponseEntity.status(payment.awaitingBank() ? HttpStatus.ACCEPTED : HttpStatus.CREATED)
			.location(URI.create("/api/v1/payments/" + payment.id()))
			.body(payment);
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
	ResponseEntity<PaymentResponse> capture(@AuthenticationPrincipal MerchantPrincipal principal,
			@PathVariable UUID id) {
		return okOrAccepted(payments.capture(principal.merchantId(), id));
	}

	@PostMapping("/{id}/void")
	ResponseEntity<PaymentResponse> voidPayment(@AuthenticationPrincipal MerchantPrincipal principal,
			@PathVariable UUID id) {
		return okOrAccepted(payments.voidPayment(principal.merchantId(), id));
	}

	@PostMapping("/{id}/refunds")
	ResponseEntity<RefundResponse> refund(@AuthenticationPrincipal MerchantPrincipal principal,
			@PathVariable UUID id, @Valid @RequestBody RefundRequest request) {
		RefundResponse refund = payments.refund(principal.merchantId(), id, request);
		return ResponseEntity
			.status(refund.status() == RefundStatus.PENDING ? HttpStatus.ACCEPTED : HttpStatus.CREATED)
			.body(refund);
	}

	@GetMapping("/{id}/refunds")
	List<RefundResponse> refunds(@AuthenticationPrincipal MerchantPrincipal principal, @PathVariable UUID id) {
		return payments.refundsOf(principal.merchantId(), id);
	}

	@GetMapping("/{id}/history")
	List<PaymentEventResponse> history(@AuthenticationPrincipal MerchantPrincipal principal, @PathVariable UUID id) {
		return payments.history(principal.merchantId(), id);
	}

	private static ResponseEntity<PaymentResponse> okOrAccepted(PaymentResponse payment) {
		return ResponseEntity.status(payment.awaitingBank() ? HttpStatus.ACCEPTED : HttpStatus.OK).body(payment);
	}

}
