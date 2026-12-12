package com.payforge.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.transaction.IllegalTransactionStateException;
import org.testcontainers.kafka.KafkaContainer;

import com.payforge.acquirer.TestCard;
import com.payforge.support.IntegrationTest;
import com.payforge.support.TestApi;
import com.payforge.support.TestApi.Session;

import tools.jackson.databind.JsonNode;

/** Phase 6: the transactional outbox, the relay and an idempotent consumer, against a real Kafka. */
@IntegrationTest
class OutboxTests {

	@Autowired
	TestApi api;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	OutboxRelay relay;

	@Autowired
	OutboxService outbox;

	@Autowired
	OutboxProperties properties;

	@Autowired
	KafkaContainer kafka;

	// ---------- writing events ----------

	@Test
	void everyStateChangeWritesOneEventInOrder() {
		Session s = api.signup();
		UUID id = api.capturedPayment(s, TestCard.APPROVED.number(), 50_000);
		api.post("/api/v1/payments/" + id + "/refunds", s.bearer(), Map.of("amountPaise", 10_000));

		assertThat(eventTypes(id)).containsExactly("payment.authorized", "payment.captured", "refund.succeeded");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id = ? AND status = 'PENDING'",
				Integer.class, id)).isEqualTo(3);
		// The payload is the same JSON the API shows, and the refund event carries the refund too.
		JsonNode last = payload(id, "refund.succeeded");
		assertThat(last.get("payment").get("status").asString()).isEqualTo("PARTIALLY_REFUNDED");
		assertThat(last.get("refund").get("amountPaise").asLong()).isEqualTo(10_000);
	}

	@Test
	void aDeclinedPaymentProducesAFailedEventAndNothingElse() {
		Session s = api.signup();
		MvcTestResult result = api.createPayment(s, TestCard.DECLINED.number(), 10_000);
		UUID id = UUID.fromString(api.body(result).get("id").asString());

		assertThat(eventTypes(id)).containsExactly("payment.failed");
	}

	@Test
	void aRejectedRequestLeavesNoEvent() {
		Session s = api.signup();
		UUID id = api.capturedPayment(s, TestCard.APPROVED.number(), 50_000);
		int before = eventTypes(id).size();

		// Captured twice: the second is an illegal transition, rolled back, so no event.
		assertThat(api.post("/api/v1/payments/" + id + "/capture", s.bearer(), Map.of())).hasStatus(409);

		assertThat(eventTypes(id)).hasSize(before);
	}

	@Test
	void anEventCannotBeWrittenOutsideATransaction() {
		Session s = api.signup();
		assertThatThrownBy(() -> outbox.record(s.merchantId(), "payment", UUID.randomUUID(), "x", Map.of()))
			.isInstanceOf(IllegalTransactionStateException.class);
	}

	// ---------- relay: order, key, exactly-once-per-publish ----------

	@Test
	void theRelayPublishesInOrderWithThePaymentIdAsKeyAndMarksTheRows() {
		Session s = api.signup();
		UUID a = api.capturedPayment(s, TestCard.APPROVED.number(), 50_000);
		UUID b = api.authorizedPayment(s, TestCard.APPROVED.number(), 20_000);

		relay.publishAll();

		List<ConsumerRecord<String, String>> records = read(Set.of(a.toString(), b.toString()), 3);
		assertThat(types(records, a)).containsExactly("payment.authorized", "payment.captured");
		assertThat(types(records, b)).containsExactly("payment.authorized");
		// Same key -> same partition -> a consumer sees them in this order.
		assertThat(records.stream().filter(r -> r.key().equals(a.toString())).map(ConsumerRecord::partition).distinct())
			.hasSize(1);
		ConsumerRecord<String, String> first = records.stream().filter(r -> r.key().equals(a.toString())).findFirst().get();
		assertThat(new String(first.headers().lastHeader("event-type").value())).isEqualTo("payment.authorized");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id IN (?, ?) AND status = 'PUBLISHED'",
				Integer.class, a, b)).isEqualTo(3);
		// A second run publishes nothing new for them.
		relay.publishAll();
		assertThat(read(Set.of(a.toString(), b.toString()), 3)).hasSize(3);
	}

	@Test
	void parallelRelaysNeverPublishTheSameEventTwice() throws Exception {
		Session s = api.signup();
		List<UUID> ids = new ArrayList<>();
		for (int i = 0; i < 12; i++) {
			ids.add(api.capturedPayment(s, TestCard.APPROVED.number(), 10_000 + i));
		}
		int threads = 4;
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		CountDownLatch go = new CountDownLatch(1);
		try {
			List<Future<Integer>> runs = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				runs.add(pool.submit(() -> {
					go.await();
					return relay.publishAll();
				}));
			}
			go.countDown();
			for (Future<Integer> run : runs) {
				run.get();
			}
		}
		finally {
			pool.shutdownNow();
		}

		Set<String> keys = new HashSet<>();
		ids.forEach(id -> keys.add(id.toString()));
		List<ConsumerRecord<String, String>> records = read(keys, 24);
		// 12 payments x (authorized + captured) = 24 messages, none duplicated, per-payment order kept.
		assertThat(records).hasSize(24);
		for (UUID id : ids) {
			assertThat(types(records, id)).containsExactly("payment.authorized", "payment.captured");
		}
	}

	// ---------- consumer: at-least-once delivery, exactly-once effect ----------

	@Test
	void aDuplicateAfterACrashBetweenPublishAndMarkIsIgnoredByTheConsumer() {
		Session s = api.signup();
		UUID id = api.capturedPayment(s, TestCard.APPROVED.number(), 50_000);
		relay.publishAll();
		await().atMost(Duration.ofSeconds(20)).until(() -> activityCount(s) == 2);

		// "Crash": Kafka had the messages, but the mark-as-published never committed. On restart
		// the rows are PENDING again and the relay publishes them a second time.
		jdbc.update("UPDATE outbox_events SET status = 'PENDING', published_at = NULL WHERE aggregate_id = ?", id);
		relay.publishAll();

		assertThat(read(Set.of(id.toString()), 4)).hasSize(4);
		// Wait long enough for the consumer to have handled the duplicates; the feed must still have 2 rows.
		await().during(Duration.ofSeconds(3)).atMost(Duration.ofSeconds(10)).until(() -> activityCount(s) == 2);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM processed_events WHERE consumer = 'dashboard-notifier' "
				+ "AND event_id IN (SELECT id FROM outbox_events WHERE aggregate_id = ?)", Integer.class, id))
			.isEqualTo(2);
	}

	@Test
	void theActivityFeedShowsTheMerchantsEventsNewestFirst() {
		Session s = api.signup();
		Session other = api.signup();
		UUID id = api.capturedPayment(s, TestCard.APPROVED.number(), 50_000);
		api.capturedPayment(other, TestCard.APPROVED.number(), 99_900);
		relay.publishAll();
		await().atMost(Duration.ofSeconds(20)).until(() -> activityCount(s) == 2 && activityCount(other) == 2);

		JsonNode feed = api.body(api.get("/api/v1/activity", s.bearer()));

		assertThat(feed).hasSize(2);
		assertThat(feed.get(0).get("type").asString()).isEqualTo("payment.captured");
		assertThat(feed.get(0).get("summary").asString()).contains("500.00").contains("captured");
		assertThat(feed.get(0).get("paymentId").asString()).isEqualTo(id.toString());
		assertThat(api.get("/api/v1/activity", null)).hasStatus(401);
	}

	// ---------- poison events ----------

	@Test
	void aPoisonEventIsParkedAfterTheMaxAttemptsAndDoesNotBlockLaterEventsForever() {
		Session s = api.signup();
		UUID payment = UUID.randomUUID();
		// 2 MB is above the producer's 1 MB limit: Kafka will never accept it, however often we retry.
		insertEvent(s, payment, "payment.captured", "x".repeat(2_000_000));
		insertEvent(s, payment, "payment.voided", "ok");

		relay.publishBatch();
		// Attempt 1 failed. The poison event is still pending, and the LATER event of the same
		// payment must not overtake it.
		assertThat(statusOf(payment, "payment.captured")).isEqualTo("PENDING");
		assertThat(attemptsOf(payment, "payment.captured")).isEqualTo(1);
		assertThat(statusOf(payment, "payment.voided")).isEqualTo("PENDING");

		relay.publishBatch();
		relay.publishBatch();
		assertThat(statusOf(payment, "payment.captured")).isEqualTo("FAILED");
		assertThat(jdbc.queryForObject("SELECT last_error FROM outbox_events WHERE aggregate_id = ? AND status = 'FAILED'",
				String.class, payment)).isNotBlank();

		// With the poison event parked, the queue moves on.
		relay.publishAll();
		assertThat(statusOf(payment, "payment.voided")).isEqualTo("PUBLISHED");
	}

	// ---------- helpers ----------

	private void insertEvent(Session s, UUID aggregate, String type, String padding) {
		String payload = "{\"payment\":{\"id\":\"" + aggregate + "\",\"amountPaise\":100},\"pad\":\"" + padding + "\"}";
		jdbc.update("INSERT INTO outbox_events (id, merchant_id, aggregate_type, aggregate_id, event_type, payload, "
				+ "next_attempt_at, created_at) VALUES (uuidv7(), ?, 'payment', ?, ?, ?::jsonb, now(), now())",
				s.merchantId(), aggregate, type, payload);
	}

	private String statusOf(UUID aggregate, String type) {
		return jdbc.queryForObject("SELECT status FROM outbox_events WHERE aggregate_id = ? AND event_type = ?",
				String.class, aggregate, type);
	}

	private int attemptsOf(UUID aggregate, String type) {
		return jdbc.queryForObject("SELECT attempts FROM outbox_events WHERE aggregate_id = ? AND event_type = ?",
				Integer.class, aggregate, type);
	}

	private List<String> eventTypes(UUID aggregate) {
		return jdbc.queryForList("SELECT event_type FROM outbox_events WHERE aggregate_id = ? ORDER BY seq", String.class,
				aggregate);
	}

	private JsonNode payload(UUID aggregate, String type) {
		String text = jdbc.queryForObject("SELECT payload::text FROM outbox_events WHERE aggregate_id = ? AND event_type = ?",
				String.class, aggregate, type);
		return new tools.jackson.databind.json.JsonMapper().readTree(text);
	}

	private int activityCount(Session s) {
		return jdbc.queryForObject("SELECT count(*) FROM merchant_activity WHERE merchant_id = ?", Integer.class,
				s.merchantId());
	}

	private List<String> types(List<ConsumerRecord<String, String>> records, UUID key) {
		var mapper = new tools.jackson.databind.json.JsonMapper();
		return records.stream()
			.filter(r -> r.key().equals(key.toString()))
			.map(r -> mapper.readTree(r.value()).get("type").asString())
			.toList();
	}

	/** Reads the topic from the beginning with a throw-away consumer group; only records with these keys. */
	private List<ConsumerRecord<String, String>> read(Set<String> keys, int expectedAtLeast) {
		Properties props = new Properties();
		props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
		props.put(ConsumerConfig.GROUP_ID_CONFIG, "test-" + UUID.randomUUID());
		props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
		props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
		props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
		List<ConsumerRecord<String, String>> found = new ArrayList<>();
		try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
			consumer.subscribe(List.of(properties.topic()));
			long deadline = System.currentTimeMillis() + 20_000;
			int quietPolls = 0;
			while (System.currentTimeMillis() < deadline && (found.size() < expectedAtLeast || quietPolls < 2)) {
				var polled = consumer.poll(Duration.ofMillis(500));
				if (polled.isEmpty()) {
					quietPolls++;
				}
				else {
					quietPolls = 0;
				}
				polled.forEach(r -> {
					if (keys.contains(r.key())) {
						found.add(r);
					}
				});
			}
		}
		return found;
	}

}
