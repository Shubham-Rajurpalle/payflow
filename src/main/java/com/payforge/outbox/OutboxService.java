package com.payforge.outbox;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import tools.jackson.databind.json.JsonMapper;

/**
 * The write side of the outbox: other modules call {@link #record} from inside the
 * transaction that changes their data.
 *
 * Why not publish to Kafka directly from the service? Two systems (database, Kafka)
 * cannot be committed together. Commit first, then publish, and a crash in between
 * loses the event. Publish first, then commit, and a rollback leaves an event for
 * something that never happened. Writing the event as a ROW in the same database
 * transaction makes it atomic with the change; delivery to Kafka becomes a separate,
 * retryable job (OutboxRelay).
 */
@Service
@RequiredArgsConstructor
public class OutboxService {

	private final JdbcTemplate jdbc;

	private final JsonMapper json;

	private final Clock clock;

	/**
	 * MANDATORY: throws if there is no transaction running. An event written outside the
	 * business transaction would defeat the whole point.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public void record(UUID merchantId, String aggregateType, UUID aggregateId, String eventType, Object data) {
		OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), java.time.ZoneOffset.UTC);
		jdbc.update("""
				INSERT INTO outbox_events (id, merchant_id, aggregate_type, aggregate_id, event_type, payload,
				                           next_attempt_at, created_at)
				VALUES (uuidv7(), ?, ?, ?, ?, ?::jsonb, ?, ?)
				""", merchantId, aggregateType, aggregateId, eventType, json.writeValueAsString(data), now, now);
	}

}
