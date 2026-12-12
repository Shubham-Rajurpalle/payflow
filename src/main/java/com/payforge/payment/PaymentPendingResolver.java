package com.payforge.payment;

import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.payforge.idempotency.IdempotentResourceResolver;
import com.payforge.idempotency.Reply;

import lombok.RequiredArgsConstructor;

/**
 * Lets the idempotency module finish a request whose process died: it asks "what is
 * this payment's state now?" and answers the client's retry with that.
 *
 * A recovered key replays the payment as it is at recovery time (200, or 202 if the
 * bank has still not answered), not the exact body of the lost response.
 */
@Component
@RequiredArgsConstructor
class PaymentPendingResolver implements IdempotentResourceResolver {

	private final PaymentTransactions tx;

	@Override
	public Optional<Reply> currentState(UUID merchantId, UUID resourceId) {
		try {
			PaymentResponse payment = tx.get(merchantId, resourceId);
			return Optional.of(new Reply(payment.awaitingBank() ? 202 : 200, payment));
		}
		catch (com.payforge.common.error.NotFoundException ex) {
			return Optional.empty();
		}
	}

}
