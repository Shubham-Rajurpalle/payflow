package com.payforge.payment;

import java.util.Arrays;
import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Publishes the payment state machine. It is public on purpose: this is API
 * documentation (an integrator needs to know which states exist and what can follow
 * each), it contains no merchant data, and it is generated from the same enum the
 * code enforces, so it can never drift from the real rules.
 */
@RestController
@RequestMapping("/api/v1/payment-states")
public class PaymentStateController {

	@GetMapping
	public List<PaymentStateResponse> states() {
		return Arrays.stream(PaymentStatus.values()).map(PaymentStateResponse::from).toList();
	}

}
