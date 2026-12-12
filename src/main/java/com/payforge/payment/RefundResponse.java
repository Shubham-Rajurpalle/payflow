package com.payforge.payment;

import java.time.Instant;
import java.util.UUID;

public record RefundResponse(UUID id, UUID paymentId, long amountPaise, RefundStatus status, String reason,
		String failureReason, Instant createdAt) {

	static RefundResponse from(Refund refund) {
		return new RefundResponse(refund.getId(), refund.getPayment().getId(), refund.getAmountPaise(),
				refund.getStatus(), refund.getReason(), refund.getFailureReason(), refund.getCreatedAt());
	}

}
