package com.payforge.payment;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

interface RefundRepository extends JpaRepository<Refund, UUID> {

	// Oldest first: ids are UUIDv7, so id order is creation order.
	List<Refund> findByPaymentIdAndMerchantIdOrderByIdAsc(UUID paymentId, UUID merchantId);

	List<Refund> findByStatusAndUpdatedAtBefore(RefundStatus status, java.time.Instant before,
			org.springframework.data.domain.Limit limit);

}
