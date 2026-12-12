package com.payforge.payment;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;

/** Queries for payments. The locking variants are used by every state change. */
public interface PaymentRepository extends JpaRepository<Payment, UUID> {

	/**
	 * WHERE id = ? AND merchant_id = ?. Ownership is part of the query itself, so there
	 * is no "load it, then remember to check the owner" step that someone could forget.
	 */
	Optional<Payment> findByIdAndMerchantId(UUID id, UUID merchantId);

	/**
	 * Same, but takes a row lock: SELECT ... FOR UPDATE. Any other transaction that tries
	 * to lock (or change) this payment waits until this one commits or rolls back.
	 *
	 * Why lock when @Version already prevents lost updates? @Version detects a conflict
	 * AFTER the work was done (at commit) and makes the loser fail. The lock makes the
	 * loser WAIT first and then re-read the new state, so it fails with the right answer
	 * ("illegal transition: already captured") instead of a vague "try again". Both are
	 * kept: the lock for ordering, @Version as the backstop if some path forgets the lock.
	 */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select p from Payment p where p.id = :id and p.merchant.id = :merchantId")
	Optional<Payment> findByIdAndMerchantIdForUpdate(@Param("id") UUID id, @Param("merchantId") UUID merchantId);

	List<Payment> findByStatusInAndUpdatedAtBefore(java.util.Collection<PaymentStatus> statuses, java.time.Instant before,
			Limit limit);

	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select p from Payment p where p.id = :id")
	Optional<Payment> findByIdForUpdate(@Param("id") UUID id);

	/**
	 * One page of a merchant's payments, newest first, for cursor ("keyset") pagination:
	 *
	 * <pre>
	 * WHERE merchant_id = ? AND id &lt; ? ORDER BY id DESC LIMIT ?
	 * </pre>
	 *
	 * "id &lt; the last id of the previous page" replaces OFFSET. The index
	 * (merchant_id, id) jumps straight to that position, so page 5,000 costs the same as
	 * page 1. OFFSET 100000 would read and throw away 100,000 rows first, and it also
	 * skips or repeats rows when new payments arrive between two page requests.
	 *
	 * Limit is Spring Data's way to pass "LIMIT n" as a method argument.
	 */
	List<Payment> findByMerchantIdAndIdLessThanOrderByIdDesc(UUID merchantId, UUID before, Limit limit);

	List<Payment> findByMerchantIdAndStatusAndIdLessThanOrderByIdDesc(UUID merchantId, PaymentStatus status,
			UUID before, Limit limit);

}
