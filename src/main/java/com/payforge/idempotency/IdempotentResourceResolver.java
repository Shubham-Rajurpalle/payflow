package com.payforge.idempotency;

import java.util.Optional;
import java.util.UUID;

/**
 * Implemented by the module that owns the resource (payment). The idempotency module
 * calls it to finish a request whose process died, WITHOUT depending on the payment
 * module: the dependency points from payment to idempotency, never back.
 */
public interface IdempotentResourceResolver {

	/** The reply that describes the resource as it is NOW, or empty if it no longer exists. */
	Optional<Reply> currentState(UUID merchantId, UUID resourceId);

}
