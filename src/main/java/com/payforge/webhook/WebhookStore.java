package com.payforge.webhook;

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

/** All SQL of the webhook module. Every read a merchant can trigger is scoped by merchant_id. */
@Repository
@Transactional
@RequiredArgsConstructor
class WebhookStore {

	record Endpoint(UUID id, UUID merchantId, String url, String description, String eventTypes,
			String secretCiphertext, boolean active, Instant createdAt) {

		boolean subscribesTo(String eventType) {
			if (eventTypes.equals("*")) {
				return true;
			}
			return List.of(eventTypes.split(",")).contains(eventType);
		}

	}

	record Delivery(UUID id, UUID endpointId, UUID merchantId, UUID eventId, String eventType, String status,
			int attempts, Instant nextAttemptAt, Integer lastStatusCode, String lastError, Instant createdAt,
			Instant deliveredAt) {
	}

	/** A delivery claimed for sending, joined with what is needed to send it. */
	record Due(UUID id, UUID endpointId, UUID eventId, String eventType, String body, int attempts, String url,
			String secretCiphertext) {
	}

	private static final RowMapper<Endpoint> ENDPOINT = (rs, n) -> new Endpoint(rs.getObject("id", UUID.class),
			rs.getObject("merchant_id", UUID.class), rs.getString("url"), rs.getString("description"),
			rs.getString("event_types"), rs.getString("secret_ciphertext"), rs.getBoolean("active"),
			rs.getObject("created_at", OffsetDateTime.class).toInstant());

	private static final RowMapper<Delivery> DELIVERY = (rs, n) -> new Delivery(rs.getObject("id", UUID.class),
			rs.getObject("endpoint_id", UUID.class), rs.getObject("merchant_id", UUID.class),
			rs.getObject("event_id", UUID.class), rs.getString("event_type"), rs.getString("status"),
			rs.getInt("attempts"), rs.getObject("next_attempt_at", OffsetDateTime.class).toInstant(),
			rs.getObject("last_status_code", Integer.class), rs.getString("last_error"),
			rs.getObject("created_at", OffsetDateTime.class).toInstant(),
			Optional.ofNullable(rs.getObject("delivered_at", OffsetDateTime.class)).map(OffsetDateTime::toInstant)
				.orElse(null));

	private final JdbcTemplate jdbc;

	// ---------- endpoints ----------

	Endpoint createEndpoint(UUID merchantId, String url, String description, String eventTypes,
			String secretCiphertext) {
		return jdbc.queryForObject("""
				INSERT INTO webhook_endpoints (id, merchant_id, url, description, event_types, secret_ciphertext)
				VALUES (uuidv7(), ?, ?, ?, ?, ?) RETURNING *
				""", ENDPOINT, merchantId, url, description, eventTypes, secretCiphertext);
	}

	@Transactional(readOnly = true)
	List<Endpoint> activeEndpoints(UUID merchantId) {
		return jdbc.query("SELECT * FROM webhook_endpoints WHERE merchant_id = ? AND active ORDER BY id", ENDPOINT,
				merchantId);
	}

	@Transactional(readOnly = true)
	Optional<Endpoint> endpoint(UUID merchantId, UUID id) {
		return jdbc.query("SELECT * FROM webhook_endpoints WHERE id = ? AND merchant_id = ? AND active", ENDPOINT, id,
				merchantId).stream().findFirst();
	}

	/** Deactivates the endpoint and cancels what was still waiting to be sent to it. */
	boolean deactivate(UUID merchantId, UUID id) {
		boolean found = jdbc.update("UPDATE webhook_endpoints SET active = FALSE WHERE id = ? AND merchant_id = ? AND active",
				id, merchantId) == 1;
		if (found) {
			jdbc.update("UPDATE webhook_deliveries SET status = 'CANCELLED' WHERE endpoint_id = ? AND status = 'PENDING'",
					id);
		}
		return found;
	}

	// ---------- deliveries ----------

	/** @return true if created; false if this endpoint already has a delivery for this event (duplicate message) */
	boolean createDelivery(UUID endpointId, UUID merchantId, UUID eventId, String eventType, String body, Instant now) {
		return jdbc.update("""
				INSERT INTO webhook_deliveries (id, endpoint_id, merchant_id, event_id, event_type, body, next_attempt_at)
				VALUES (uuidv7(), ?, ?, ?, ?, ?, ?)
				ON CONFLICT (endpoint_id, event_id) DO NOTHING
				""", endpointId, merchantId, eventId, eventType, body, utc(now)) == 1;
	}

	/**
	 * Claims due deliveries by pushing their next_attempt_at into the future (a "lease"), in one short
	 * transaction. The HTTP calls then happen with NO transaction open. If this process dies while
	 * sending, the lease simply runs out and the delivery is picked up again (at-least-once, so
	 * receivers must de-duplicate by event id).
	 *
	 * FOR UPDATE SKIP LOCKED: two dispatchers claim different rows, never the same one.
	 */
	List<Due> lease(Instant now, Instant leaseUntil, int limit) {
		return jdbc.query("""
				UPDATE webhook_deliveries d SET next_attempt_at = ?
				FROM webhook_endpoints e
				WHERE e.id = d.endpoint_id AND e.active
				  AND d.id IN (SELECT id FROM webhook_deliveries
				               WHERE status = 'PENDING' AND next_attempt_at <= ?
				               ORDER BY next_attempt_at LIMIT ? FOR UPDATE SKIP LOCKED)
				RETURNING d.id, d.endpoint_id, d.event_id, d.event_type, d.body, d.attempts, e.url, e.secret_ciphertext
				""", (rs, n) -> new Due(rs.getObject("id", UUID.class), rs.getObject("endpoint_id", UUID.class),
				rs.getObject("event_id", UUID.class), rs.getString("event_type"), rs.getString("body"),
				rs.getInt("attempts"), rs.getString("url"), rs.getString("secret_ciphertext")), utc(leaseUntil),
				utc(now), limit);
	}

	void markDelivered(UUID id, int statusCode, Instant now) {
		jdbc.update("""
				UPDATE webhook_deliveries SET status = 'DELIVERED', attempts = attempts + 1, last_status_code = ?,
				       last_error = NULL, delivered_at = ? WHERE id = ?
				""", statusCode, utc(now), id);
	}

	void markRetry(UUID id, Integer statusCode, String error, Instant nextAttempt) {
		jdbc.update("""
				UPDATE webhook_deliveries SET attempts = attempts + 1, last_status_code = ?, last_error = ?,
				       next_attempt_at = ? WHERE id = ?
				""", statusCode, error, utc(nextAttempt), id);
	}

	void markFailed(UUID id, Integer statusCode, String error) {
		jdbc.update("""
				UPDATE webhook_deliveries SET status = 'FAILED', attempts = attempts + 1, last_status_code = ?,
				       last_error = ? WHERE id = ?
				""", statusCode, error, id);
	}

	@Transactional(readOnly = true)
	List<Delivery> deliveries(UUID merchantId, String status, int limit) {
		return status == null
				? jdbc.query("SELECT * FROM webhook_deliveries WHERE merchant_id = ? ORDER BY created_at DESC, id DESC LIMIT ?",
						DELIVERY, merchantId, limit)
				: jdbc.query("SELECT * FROM webhook_deliveries WHERE merchant_id = ? AND status = ? ORDER BY created_at DESC, id DESC LIMIT ?",
						DELIVERY, merchantId, status, limit);
	}

	@Transactional(readOnly = true)
	Optional<Delivery> delivery(UUID merchantId, UUID id) {
		return jdbc.query("SELECT * FROM webhook_deliveries WHERE id = ? AND merchant_id = ?", DELIVERY, id, merchantId)
			.stream()
			.findFirst();
	}

	/** Manual replay: back to PENDING, attempts reset. Only for finished deliveries; the endpoint must be active. */
	boolean replay(UUID merchantId, UUID id, Instant now) {
		return jdbc.update("""
				UPDATE webhook_deliveries d SET status = 'PENDING', attempts = 0, next_attempt_at = ?, last_error = NULL
				WHERE d.id = ? AND d.merchant_id = ? AND d.status IN ('FAILED', 'DELIVERED')
				  AND EXISTS (SELECT 1 FROM webhook_endpoints e WHERE e.id = d.endpoint_id AND e.active)
				""", utc(now), id, merchantId) == 1;
	}

	@Transactional(readOnly = true)
	int countEndpoints(UUID merchantId) {
		return jdbc.queryForObject("SELECT count(*) FROM webhook_endpoints WHERE merchant_id = ? AND active",
				Integer.class, merchantId);
	}

	private static OffsetDateTime utc(Instant instant) {
		return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
	}

}
