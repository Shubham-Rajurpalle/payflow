package com.payforge.auth;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

interface ApiKeyRepository extends JpaRepository<ApiKey, UUID> {

	Optional<ApiKey> findByKeyId(String keyId);

	/**
	 * Used on every API-key request. "join fetch" loads the key and its merchant in ONE
	 * query; without it, reading key.getMerchant().isActive() would trigger a second SELECT.
	 */
	@Query("select k from ApiKey k join fetch k.merchant where k.secretHash = :secretHash")
	Optional<ApiKey> findWithMerchantBySecretHash(@Param("secretHash") String secretHash);

	// Property path "merchant.id": WHERE merchant_id = ? with no join. Newest first, because UUIDv7 sorts by time.
	List<ApiKey> findByMerchantIdOrderByIdDesc(UUID merchantId);

	// Scoped by merchant: another merchant's key id simply finds nothing.
	Optional<ApiKey> findByIdAndMerchantId(UUID id, UUID merchantId);

	/**
	 * Records "this key was just used", but at most once per interval: the WHERE clause
	 * skips the write when last_used_at is already recent. A key making 100 requests a
	 * second would otherwise cause 100 row updates a second for a value nobody needs that precisely.
	 */
	@Modifying
	@Query("""
			update ApiKey k set k.lastUsedAt = :now
			where k.id = :id and (k.lastUsedAt is null or k.lastUsedAt < :staleBefore)
			""")
	int touchLastUsed(@Param("id") UUID id, @Param("now") Instant now, @Param("staleBefore") Instant staleBefore);

}
