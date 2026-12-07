package com.payforge.payment;

import java.util.List;

/** One row of the state machine, as shown to API users and the dashboard. */
public record PaymentStateResponse(PaymentStatus status, boolean terminal, List<PaymentStatus> next) {

	static PaymentStateResponse from(PaymentStatus status) {
		return new PaymentStateResponse(status, status.isTerminal(), List.copyOf(status.allowedTransitions()));
	}

}
