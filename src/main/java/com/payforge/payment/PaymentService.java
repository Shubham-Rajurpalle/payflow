package com.payforge.payment;

import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.payforge.common.error.NotFoundException;

import lombok.RequiredArgsConstructor;

/** The payment module's public API. Phase 3 adds create, capture, void and refund. */
@Service
@RequiredArgsConstructor
public class PaymentService {

	private final PaymentRepository payments;

	/**
	 * readOnly: Hibernate skips change detection, and the driver can route the query to a
	 * read replica. The mapping to PaymentResponse happens inside the transaction, so the
	 * entity never leaves this class.
	 */
	@Transactional(readOnly = true)
	public PaymentResponse get(UUID merchantId, UUID paymentId) {
		// Another merchant's payment and a payment that does not exist give the same 404.
		return payments.findByIdAndMerchantId(paymentId, merchantId)
			.map(PaymentResponse::from)
			.orElseThrow(() -> new NotFoundException("Payment"));
	}

}
