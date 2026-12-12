package com.payforge.idempotency;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

/**
 * Every SQL statement the idempotency feature needs. Plain SQL through JdbcTemplate
 * and not JPA, because the whole design rests on two statements JPA cannot express:
 * "INSERT ... ON CONFLICT DO NOTHING" and conditional UPDATEs whose affected-row count
 * is the answer.
 *
 * Each method is its own short transaction (@Transactional on the class). IdempotencyService,
 * the caller, has no transaction, so the claim is COMMITTED before the business action
 * starts. That is what makes a second request see it, and what keeps a unique-key
 * violation out of the business transaction (known issue 1): there is no exception to
 * catch at all, because ON CONFLICT DO NOTHING simply reports 0 rows.
 */
@Repository
@Transactional
@RequiredArgsConstructor
class IdempotencyStore {

	private static final RowMapper<StoredKey> MAPPER = (rs, rowNum) -> new StoredKey(
			rs.getObject("id", UUID.class), rs.getObject("merchant_id", UUID.class), rs.getString("request_hash"),
			rs.getString("status"), rs.getObject("response_status", Integer.class), rs.getString("response_body"),
			rs.getString("response_location"), rs.getObject("resource_id", UUID.class),
			rs.getObject("created_at", OffsetDateTime.class), rs.getObject("expires_at", OffsetDateTime.class));

	private final JdbcTemplate jdbc;

	/**
	 * @return the new row's id if THIS call created it (this request now owns the key);
	 * empty if the key already existed. RETURNING gives back zero rows on a conflict.
	 */
	Optional<UUID> claim(UUID merchantId, String key, String requestHash, Instant now, Instant expiresAt) {
		// uuidv7() is built into PostgreSQL 18: time-ordered ids, same idea as ADR 002.
		return jdbc.query("""
				INSERT INTO idempotency_keys (id, merchant_id, idem_key, request_hash, status, created_at, expires_at)
				VALUES (uuidv7(), ?, ?, ?, 'PROCESSING', ?, ?)
				ON CONFLICT (merchant_id, idem_key) DO NOTHING
				RETURNING id
				""", (rs, rowNum) -> rs.getObject(1, UUID.class), merchantId, key, requestHash, utc(now),
				utc(expiresAt)).stream().findFirst();
	}

	@Transactional(readOnly = true)
	Optional<StoredKey> find(UUID merchantId, String key) {
		return jdbc.query("SELECT * FROM idempotency_keys WHERE merchant_id = ? AND idem_key = ?", MAPPER, merchantId,
				key).stream().findFirst();
	}

	/** A FAILED key may be tried again. The WHERE clause makes sure only one caller wins it. */
	boolean reclaimFailed(UUID id, Instant now, Instant expiresAt) {
		return jdbc.update("""
				UPDATE idempotency_keys SET status = 'PROCESSING', created_at = ?, expires_at = ?
				WHERE id = ? AND status = 'FAILED'
				""", utc(now), utc(expiresAt), id) == 1;
	}

	/** Removes a key that outlived its TTL (only if it still has), so the same key can be used again. */
	boolean deleteIfExpired(UUID id, Instant now) {
		return jdbc.update("DELETE FROM idempotency_keys WHERE id = ? AND expires_at < ?", id, utc(now)) == 1;
	}

	void bindResource(UUID id, UUID resourceId) {
		jdbc.update("UPDATE idempotency_keys SET resource_id = ? WHERE id = ?", resourceId, id);
	}

	void complete(UUID id, int responseStatus, String responseBody, String location) {
		jdbc.update("""
				UPDATE idempotency_keys
				SET status = 'COMPLETED', response_status = ?, response_body = ?, response_location = ?
				WHERE id = ?
				""", responseStatus, responseBody, location, id);
	}

	void fail(UUID id) {
		jdbc.update("UPDATE idempotency_keys SET status = 'FAILED' WHERE id = ? AND status = 'PROCESSING'", id);
	}

	void delete(UUID id) {
		jdbc.update("DELETE FROM idempotency_keys WHERE id = ?", id);
	}

	@Transactional(readOnly = true)
	List<StoredKey> findStuck(Instant olderThan) {
		return jdbc.query("SELECT * FROM idempotency_keys WHERE status = 'PROCESSING' AND created_at < ?", MAPPER,
				utc(olderThan));
	}

	int deleteExpired(Instant now) {
		return jdbc.update("DELETE FROM idempotency_keys WHERE expires_at < ?", utc(now));
	}

	// The PostgreSQL driver does not accept java.time.Instant directly; OffsetDateTime it does.
	private static OffsetDateTime utc(Instant instant) {
		return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
	}

}
