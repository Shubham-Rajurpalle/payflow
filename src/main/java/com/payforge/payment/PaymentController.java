package com.payforge.payment;

import java.util.UUID;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.payforge.auth.MerchantPrincipal;

import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/v1/payments")
@RequiredArgsConstructor
class PaymentController {

	private final PaymentService payments;

	@GetMapping("/{id}")
	PaymentResponse get(@AuthenticationPrincipal MerchantPrincipal principal, @PathVariable UUID id) {
		return payments.get(principal.merchantId(), id);
	}

}
