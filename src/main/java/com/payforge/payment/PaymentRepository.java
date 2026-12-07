package com.payforge.payment;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

/** Pagination and row locks are added in Phases 3 to 5. */
public interface PaymentRepository extends JpaRepository<Payment, UUID> {

	/**
	 * WHERE id = ? AND merchant_id = ?. Ownership is part of the query itself, so there
	 * is no "load it, then remember to check the owner" step that someone could forget.
	 */
	Optional<Payment> findByIdAndMerchantId(UUID id, UUID merchantId);

}
