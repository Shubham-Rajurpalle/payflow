package com.payforge.outbox;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.json.JsonMapper;

/**
 * The read side of the outbox: moves pending rows to Kafka.
 *
 * <pre>
 * BEGIN
 *   SELECT ... WHERE status = 'PENDING' ... FOR UPDATE SKIP LOCKED      claim a batch
 *   for each row: kafka.send(key = paymentId).get()                      wait for the broker's ack
 *   UPDATE ... SET status = 'PUBLISHED'                                  mark them
 * COMMIT
 * </pre>
 *
 * Guarantees, and what they cost:
 * <ul>
 * <li><b>At least once.</b> If the process dies after Kafka acknowledged but before COMMIT, the rows are
 * still PENDING and are published again. Consumers must therefore be idempotent (processed_events).</li>
 * <li><b>No double publishing between instances</b> (known issue 9): FOR UPDATE SKIP LOCKED lets a second
 * instance skip rows the first has claimed instead of waiting for or re-claiming them.</li>
 * <li><b>Order per payment.</b> The key is the payment id, so one payment's events share a partition and
 * keep their order. The query additionally never claims an event while an EARLIER pending event of the same
 * payment exists, so a retry cannot let a later event overtake it, and two instances cannot split one
 * payment's events.</li>
 * </ul>
 *
 * Holding a transaction open while talking to Kafka is acceptable here (unlike the bank call in the
 * payment flow): it touches only outbox rows no request waits for, and the lock IS the claim.
 */
@Component
@Slf4j
public class OutboxRelay {

	private static final Duration MAX_BACKOFF = Duration.ofMinutes(5);

	private final JdbcTemplate jdbc;

	private final KafkaTemplate<String, String> kafka;

	private final OutboxProperties properties;

	private final JsonMapper json;

	private final Clock clock;

	private final TransactionTemplate tx;

	OutboxRelay(JdbcTemplate jdbc, KafkaTemplate<String, String> kafka, OutboxProperties properties, JsonMapper json,
			Clock clock, PlatformTransactionManager transactionManager) {
		this.jdbc = jdbc;
		this.kafka = kafka;
		this.properties = properties;
		this.json = json;
		this.clock = clock;
		this.tx = new TransactionTemplate(transactionManager);
	}

	private record Row(UUID id, UUID merchantId, UUID aggregateId, String eventType, String payload,
			OffsetDateTime createdAt, int attempts) {
	}

	/** Publishes until nothing is left that is due. Returns how many events were published. */
	public int publishAll() {
		int total = 0;
		int published;
		do {
			published = publishBatch();
			total += published;
		}
		while (published > 0);
		return total;
	}

	/** One claim-publish-mark cycle in one transaction. */
	public int publishBatch() {
		Integer published = tx.execute(status -> {
			Instant now = clock.instant();
			List<Row> rows = claim(now);
			List<UUID> done = new ArrayList<>();
			// If an event fails, its payment's LATER events in this batch must not go out before it.
			Set<UUID> blocked = new HashSet<>();
			for (Row row : rows) {
				if (blocked.contains(row.aggregateId())) {
					continue;
				}
				try {
					send(row);
					done.add(row.id());
				}
				catch (Exception ex) {
					blocked.add(row.aggregateId());
					recordFailure(row, ex, now);
				}
			}
			markPublished(done, now);
			return done.size();
		});
		return published == null ? 0 : published;
	}

	private List<Row> claim(Instant now) {
		return jdbc.query("""
				SELECT e.id, e.merchant_id, e.aggregate_id, e.event_type, e.payload::text AS payload,
				       e.created_at, e.attempts
				FROM outbox_events e
				WHERE e.status = 'PENDING'
				  AND e.next_attempt_at <= ?
				  AND NOT EXISTS (SELECT 1 FROM outbox_events earlier
				                  WHERE earlier.aggregate_id = e.aggregate_id
				                    AND earlier.status = 'PENDING'
				                    AND earlier.id < e.id)
				ORDER BY e.id
				LIMIT ?
				FOR UPDATE OF e SKIP LOCKED
				""",
				(rs, n) -> new Row(rs.getObject("id", UUID.class), rs.getObject("merchant_id", UUID.class),
						rs.getObject("aggregate_id", UUID.class), rs.getString("event_type"),
						rs.getString("payload"), rs.getObject("created_at", OffsetDateTime.class),
						rs.getInt("attempts")),
				utc(now), properties.batchSize());
	}

	private void send(Row row) throws Exception {
		// The message is an envelope: consumers get a stable id (for de-duplication), the type and the data.
		String value = json.writeValueAsString(new Envelope(row.id(), row.merchantId(), row.eventType(),
				row.createdAt().toInstant(), json.readTree(row.payload())));
		ProducerRecord<String, String> record = new ProducerRecord<>(properties.topic(),
				row.aggregateId().toString(), value);
		// Also as headers, so a consumer can route or de-duplicate without parsing the body.
		record.headers().add("event-id", row.id().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
		record.headers().add("event-type", row.eventType().getBytes(java.nio.charset.StandardCharsets.UTF_8));
		// Wait for the acknowledgement (acks=all): "sent" is not "stored".
		kafka.send(record).get(properties.sendTimeout().toMillis(), TimeUnit.MILLISECONDS);
	}

	private void recordFailure(Row row, Exception ex, Instant now) {
		int attempts = row.attempts() + 1;
		String error = truncate(ex.getClass().getSimpleName() + ": " + ex.getMessage());
		if (attempts >= properties.maxAttempts()) {
			// A poison event: retrying will not help. Park it and make noise; do not block the queue forever.
			jdbc.update("UPDATE outbox_events SET status = 'FAILED', attempts = ?, last_error = ? WHERE id = ?",
					attempts, error, row.id());
			log.error("ALERT outbox event {} ({}) for payment {} failed {} times and is parked as FAILED: {}",
					row.id(), row.eventType(), row.aggregateId(), attempts, error);
			return;
		}
		Duration delay = properties.backoffBase().multipliedBy(1L << Math.min(attempts - 1, 20));
		if (delay.compareTo(MAX_BACKOFF) > 0) {
			delay = MAX_BACKOFF;
		}
		jdbc.update("UPDATE outbox_events SET attempts = ?, last_error = ?, next_attempt_at = ? WHERE id = ?",
				attempts, error, utc(now.plus(delay)), row.id());
		log.warn("Outbox event {} failed (attempt {}), retrying in {}: {}", row.id(), attempts, delay, error);
	}

	private void markPublished(List<UUID> ids, Instant now) {
		if (ids.isEmpty()) {
			return;
		}
		jdbc.update("UPDATE outbox_events SET status = 'PUBLISHED', published_at = ? WHERE id = ANY (?)", utc(now),
				ids.toArray(UUID[]::new));
	}

	private static OffsetDateTime utc(Instant instant) {
		return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
	}

	private static String truncate(String text) {
		return text == null ? null : text.length() <= 500 ? text : text.substring(0, 500);
	}

	/** What goes on the topic. */
	public record Envelope(UUID id, UUID merchantId, String type, Instant createdAt, tools.jackson.databind.JsonNode data) {
	}

}
