package com.payforge.payment;

import java.time.Instant;

/** One line of a payment's status history: "at this time it went from X to Y". */
public record PaymentEventResponse(PaymentStatus from, PaymentStatus to, String reason, Instant at) {

	static PaymentEventResponse from(PaymentStatusHistory row) {
		return new PaymentEventResponse(row.getFromStatus(), row.getToStatus(), row.getReason(), row.getCreatedAt());
	}

}
