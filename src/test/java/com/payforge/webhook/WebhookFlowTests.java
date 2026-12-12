package com.payforge.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import com.payforge.acquirer.TestCard;
import com.payforge.outbox.OutboxRelay;
import com.payforge.support.IntegrationTest;
import com.payforge.support.TestApi;
import com.payforge.support.TestApi.Session;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Phase 7 end to end: payment -> outbox -> Kafka -> delivery row -> signed HTTP request to a real
 * (local) receiver, with retries, give-up, replay and the SSRF guard on the real send path.
 */
@IntegrationTest
class WebhookFlowTests {

	/** A tiny merchant server: records every request and answers with a status we choose. */
	static class Receiver {

		record Hit(String path, String body, String signature, String eventId, String eventType) {
		}

		final List<Hit> hits = new CopyOnWriteArrayList<>();

		final AtomicInteger status = new AtomicInteger(200);

		volatile long delayMillis = 0;

		volatile String redirectTo;

		HttpServer server;

		Receiver start() throws IOException {
			server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
			server.setExecutor(Executors.newCachedThreadPool());
			server.createContext("/", exchange -> {
				String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
				hits.add(new Hit(exchange.getRequestURI().getPath(), body,
						exchange.getRequestHeaders().getFirst("PayForge-Signature"),
						exchange.getRequestHeaders().getFirst("PayForge-Event-Id"),
						exchange.getRequestHeaders().getFirst("PayForge-Event-Type")));
				try {
					if (delayMillis > 0) {
						Thread.sleep(delayMillis);
					}
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
				}
				if (redirectTo != null && exchange.getRequestURI().getPath().equals("/hook")) {
					exchange.getResponseHeaders().add("Location", redirectTo);
					exchange.sendResponseHeaders(302, -1);
				}
				else {
					exchange.sendResponseHeaders(status.get(), -1);
				}
				exchange.close();
			});
			server.start();
			return this;
		}

		String url() {
			return "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
		}

		void stop() {
			server.stop(0);
		}

	}

	@Autowired
	TestApi api;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	OutboxRelay relay;

	@Autowired
	WebhookDispatcher dispatcher;

	@Autowired
	WebhookStore store;

	@Autowired
	SecretCipher cipher;

	@Autowired
	WebhookProperties properties;

	@Autowired
	JsonMapper json;

	Receiver receiver;

	@BeforeEach
	void startReceiver() throws IOException {
		receiver = new Receiver().start();
	}

	@AfterEach
	void stopReceiver() {
		receiver.stop();
	}

	/** Registers the receiver as an endpoint and returns {id, secret}. */
	private JsonNode register(Session s, String url, String... eventTypes) {
		Map<String, Object> body = eventTypes.length == 0 ? Map.of("url", url)
				: Map.of("url", url, "eventTypes", List.of(eventTypes));
		return api.body(api.post("/api/v1/webhook-endpoints", s.bearer(), body));
	}

	private void dispatchAll() {
		int n;
		do {
			n = dispatcher.dispatchDue();
		}
		while (n > 0);
	}

	private int deliveryCount(UUID endpoint) {
		return jdbc.queryForObject("SELECT count(*) FROM webhook_deliveries WHERE endpoint_id = ?", Integer.class,
				endpoint);
	}

	private void makeDue(UUID endpoint) {
		jdbc.update("UPDATE webhook_deliveries SET next_attempt_at = now() - interval '1 second' "
				+ "WHERE endpoint_id = ? AND status = 'PENDING'", endpoint);
	}

	// ---------- the whole path ----------

	@Test
	void aCapturedPaymentIsDeliveredSignedToTheMerchantsEndpoint() {
		Session s = api.signup();
		JsonNode endpoint = register(s, receiver.url());
		UUID endpointId = UUID.fromString(endpoint.get("id").asString());
		String secret = endpoint.get("secret").asString();
		assertThat(secret).startsWith("whsec_");

		UUID paymentId = api.capturedPayment(s, TestCard.APPROVED.number(), 49_900);
		relay.publishAll();
		await().atMost(Duration.ofSeconds(20)).until(() -> deliveryCount(endpointId) == 2);
		dispatchAll();

		assertThat(receiver.hits).hasSize(2);
		Set<String> types = new HashSet<>();
		for (Receiver.Hit hit : receiver.hits) {
			// The receiver verifies exactly as the docs tell it to.
			assertThat(WebhookSignature.verify(secret, hit.signature(), hit.body(), properties.signatureTolerance(),
					Instant.now())).isTrue();
			JsonNode event = json.readTree(hit.body());
			assertThat(event.get("id").asString()).isEqualTo(hit.eventId());
			assertThat(event.get("type").asString()).isEqualTo(hit.eventType());
			assertThat(event.get("data").get("payment").get("id").asString()).isEqualTo(paymentId.toString());
			assertThat(event.has("merchantId")).isFalse();
			types.add(hit.eventType());
		}
		assertThat(types).containsExactlyInAnyOrder("payment.authorized", "payment.captured");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM webhook_deliveries WHERE endpoint_id = ? AND status = 'DELIVERED'",
				Integer.class, endpointId)).isEqualTo(2);
	}

	@Test
	void theSecretIsShownOnceAndStoredEncrypted() {
		Session s = api.signup();
		JsonNode created = register(s, receiver.url());
		String secret = created.get("secret").asString();
		UUID id = UUID.fromString(created.get("id").asString());

		JsonNode listed = api.body(api.get("/api/v1/webhook-endpoints", s.bearer()));
		assertThat(listed).hasSize(1);
		assertThat(listed.get(0).has("secret")).isFalse();
		String stored = jdbc.queryForObject("SELECT secret_ciphertext FROM webhook_endpoints WHERE id = ?", String.class, id);
		assertThat(stored).doesNotContain(secret).doesNotContain("whsec");
		assertThat(cipher.decrypt(stored)).isEqualTo(secret);
	}

	@Test
	void anEndpointOnlyReceivesTheEventTypesItSubscribedTo() {
		Session s = api.signup();
		JsonNode endpoint = register(s, receiver.url(), "payment.captured");
		UUID endpointId = UUID.fromString(endpoint.get("id").asString());

		api.capturedPayment(s, TestCard.APPROVED.number(), 10_000);
		relay.publishAll();
		await().atMost(Duration.ofSeconds(20)).until(() -> deliveryCount(endpointId) >= 1);
		dispatchAll();

		assertThat(receiver.hits).hasSize(1);
		assertThat(receiver.hits.get(0).eventType()).isEqualTo("payment.captured");
	}

	@Test
	void aDuplicateKafkaMessageDoesNotCreateAnotherDelivery() {
		Session s = api.signup();
		UUID endpointId = UUID.fromString(register(s, receiver.url()).get("id").asString());
		UUID paymentId = api.authorizedPayment(s, TestCard.APPROVED.number(), 10_000);
		relay.publishAll();
		await().atMost(Duration.ofSeconds(20)).until(() -> deliveryCount(endpointId) == 1);

		// the relay "crashed before marking": the same event goes out again
		jdbc.update("UPDATE outbox_events SET status = 'PENDING', published_at = NULL WHERE aggregate_id = ?", paymentId);
		relay.publishAll();

		await().during(Duration.ofSeconds(3)).atMost(Duration.ofSeconds(10)).until(() -> deliveryCount(endpointId) == 1);
		dispatchAll();
		assertThat(receiver.hits).hasSize(1);
	}

	@Test
	void theTestButtonSendsAWebhookTestEvent() {
		Session s = api.signup();
		JsonNode endpoint = register(s, receiver.url(), "payment.captured");
		String id = endpoint.get("id").asString();

		var result = api.post("/api/v1/webhook-endpoints/" + id + "/test", s.bearer(), Map.of());
		assertThat(result).hasStatus(202);
		dispatchAll();

		assertThat(receiver.hits).hasSize(1);
		assertThat(receiver.hits.get(0).eventType()).isEqualTo("webhook.test");
		assertThat(WebhookSignature.verify(endpoint.get("secret").asString(), receiver.hits.get(0).signature(),
				receiver.hits.get(0).body(), Duration.ofMinutes(5), Instant.now())).isTrue();
	}

	// ---------- retries, give-up, replay ----------

	@Test
	void aFailingEndpointIsRetriedWithBackoffThenGivenUpAndCanBeReplayed() {
		Session s = api.signup();
		UUID endpointId = UUID.fromString(register(s, receiver.url(), "payment.authorized").get("id").asString());
		receiver.status.set(500);
		api.authorizedPayment(s, TestCard.APPROVED.number(), 10_000);
		relay.publishAll();
		await().atMost(Duration.ofSeconds(20)).until(() -> deliveryCount(endpointId) == 1);

		// Test config: retry delays are 1 h and 2 h, so 3 attempts in total.
		dispatchAll();
		Map<String, Object> d = jdbc.queryForMap("SELECT * FROM webhook_deliveries WHERE endpoint_id = ?", endpointId);
		assertThat(d.get("status")).isEqualTo("PENDING");
		assertThat(d.get("attempts")).isEqualTo(1);
		assertThat(d.get("last_status_code")).isEqualTo(500);
		long minutesUntilRetry = jdbc.queryForObject("SELECT extract(epoch FROM (next_attempt_at - now()))::bigint / 60 "
				+ "FROM webhook_deliveries WHERE endpoint_id = ?", Long.class, endpointId);
		assertThat(minutesUntilRetry).isBetween(50L, 70L); // 1 h +- 10 % jitter

		// Not due yet: dispatching again sends nothing.
		dispatchAll();
		assertThat(receiver.hits).hasSize(1);

		makeDue(endpointId);
		dispatchAll();
		assertThat(jdbc.queryForObject("SELECT attempts FROM webhook_deliveries WHERE endpoint_id = ?", Integer.class,
				endpointId)).isEqualTo(2);
		makeDue(endpointId);
		dispatchAll();

		assertThat(jdbc.queryForObject("SELECT status FROM webhook_deliveries WHERE endpoint_id = ?", String.class,
				endpointId)).isEqualTo("FAILED");
		assertThat(receiver.hits).hasSize(3);
		// Every attempt sent byte-for-byte the same body, signed with a fresh timestamp.
		assertThat(receiver.hits.stream().map(Receiver.Hit::body).distinct()).hasSize(1);
		makeDue(endpointId);
		dispatchAll();
		assertThat(receiver.hits).hasSize(3); // given up: nothing more is sent by itself

		// The merchant fixes their server and replays by hand.
		receiver.status.set(200);
		String deliveryId = jdbc.queryForObject("SELECT id FROM webhook_deliveries WHERE endpoint_id = ?", String.class,
				endpointId);
		assertThat(api.post("/api/v1/webhook-deliveries/" + deliveryId + "/replay", s.bearer(), Map.of()))
			.hasStatus(202);
		dispatchAll();

		assertThat(receiver.hits).hasSize(4);
		assertThat(jdbc.queryForObject("SELECT status FROM webhook_deliveries WHERE endpoint_id = ?", String.class,
				endpointId)).isEqualTo("DELIVERED");
	}

	@Test
	void aDeliveredOrPendingDeliveryCannotBeReplayedWhileItIsPending() {
		Session s = api.signup();
		JsonNode endpoint = register(s, receiver.url());
		var test = api.body(api.post("/api/v1/webhook-endpoints/" + endpoint.get("id").asString() + "/test", s.bearer(),
				Map.of()));
		// PENDING: not replayable
		assertThat(api.post("/api/v1/webhook-deliveries/" + test.get("id").asString() + "/replay", s.bearer(), Map.of()))
			.hasStatus(409);
	}

	@Test
	void aSlowEndpointTimesOutAndIsRetried() {
		Session s = api.signup();
		JsonNode endpoint = register(s, receiver.url());
		UUID endpointId = UUID.fromString(endpoint.get("id").asString());
		receiver.delayMillis = 3_000; // test timeout is 1 s
		api.post("/api/v1/webhook-endpoints/" + endpointId + "/test", s.bearer(), Map.of());

		dispatchAll();

		Map<String, Object> d = jdbc.queryForMap("SELECT * FROM webhook_deliveries WHERE endpoint_id = ?", endpointId);
		assertThat(d.get("status")).isEqualTo("PENDING");
		assertThat(d.get("last_error").toString()).contains("Timed out");
		assertThat(d.get("last_status_code")).isNull();
	}

	@Test
	void redirectsAreNotFollowed() {
		Session s = api.signup();
		JsonNode endpoint = register(s, receiver.url());
		UUID endpointId = UUID.fromString(endpoint.get("id").asString());
		receiver.redirectTo = receiver.url().replace("/hook", "/elsewhere");
		api.post("/api/v1/webhook-endpoints/" + endpointId + "/test", s.bearer(), Map.of());

		dispatchAll();

		assertThat(receiver.hits).hasSize(1); // /elsewhere was never requested
		assertThat(receiver.hits.get(0).path()).isEqualTo("/hook");
		assertThat(jdbc.queryForObject("SELECT last_status_code FROM webhook_deliveries WHERE endpoint_id = ?",
				Integer.class, endpointId)).isEqualTo(302);
		assertThat(jdbc.queryForObject("SELECT status FROM webhook_deliveries WHERE endpoint_id = ?", String.class,
				endpointId)).isEqualTo("PENDING");
	}

	@Test
	void parallelDispatchersSendEveryDeliveryExactlyOnce() throws Exception {
		Session s = api.signup();
		JsonNode endpoint = register(s, receiver.url());
		UUID endpointId = UUID.fromString(endpoint.get("id").asString());
		for (int i = 0; i < 45; i++) {
			store.createDelivery(endpointId, s.merchantId(), UUID.randomUUID(), "payment.captured",
					"{\"n\":" + i + "}", Instant.now());
		}
		ExecutorService pool = Executors.newFixedThreadPool(4);
		CountDownLatch go = new CountDownLatch(1);
		try {
			List<Future<Integer>> runs = new ArrayList<>();
			for (int i = 0; i < 4; i++) {
				runs.add(pool.submit(() -> {
					go.await();
					int sent = 0;
					int n;
					do {
						n = dispatcher.dispatchDue();
						sent += n;
					}
					while (n > 0);
					return sent;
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

		assertThat(receiver.hits).hasSize(45);
		assertThat(receiver.hits.stream().map(Receiver.Hit::eventId).distinct()).hasSize(45);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM webhook_deliveries WHERE endpoint_id = ? AND status = 'DELIVERED'",
				Integer.class, endpointId)).isEqualTo(45);
	}

	// ---------- SSRF on the real paths ----------

	@Test
	void registeringAnInternalAddressIsRejected() {
		Session s = api.signup();
		for (String url : new String[] { "https://169.254.169.254/latest/meta-data/", "http://10.0.0.5/hook",
				"https://192.168.1.10/", "http://[::ffff:169.254.169.254]/", "ftp://example.com/", "file:///etc/passwd",
				"https://user:pw@93.184.216.34/" }) {
			var result = api.post("/api/v1/webhook-endpoints", s.bearer(), Map.of("url", url));
			assertThat(result).as(url).hasStatus(400);
			assertThat(api.body(result).get("code").asString()).isEqualTo("webhook_url_invalid");
		}
		assertThat(api.body(api.get("/api/v1/webhook-endpoints", s.bearer()))).isEmpty();
	}

	@Test
	void anEndpointThatBecameInternalAfterRegistrationIsBlockedAtSendTime() {
		// DNS rebinding in miniature: the URL passed validation once; now it points inside. We re-check on every send.
		Session s = api.signup();
		UUID endpointId = UUID.fromString(register(s, receiver.url()).get("id").asString());
		jdbc.update("UPDATE webhook_endpoints SET url = 'http://169.254.169.254/latest/meta-data/' WHERE id = ?", endpointId);
		api.post("/api/v1/webhook-endpoints/" + endpointId + "/test", s.bearer(), Map.of());

		dispatchAll();

		assertThat(jdbc.queryForObject("SELECT last_error FROM webhook_deliveries WHERE endpoint_id = ?", String.class,
				endpointId)).startsWith("Blocked");
		assertThat(receiver.hits).isEmpty();
	}

	// ---------- API rules ----------

	@Test
	void anotherMerchantCannotSeeTestReplayOrDeleteMyEndpoint() {
		Session mine = api.signup();
		Session theirs = api.signup();
		JsonNode endpoint = register(mine, receiver.url());
		String id = endpoint.get("id").asString();
		var delivery = api.body(api.post("/api/v1/webhook-endpoints/" + id + "/test", mine.bearer(), Map.of()));

		assertThat(api.post("/api/v1/webhook-endpoints/" + id + "/test", theirs.bearer(), Map.of())).hasStatus(404);
		assertThat(api.delete("/api/v1/webhook-endpoints/" + id, theirs.bearer())).hasStatus(404);
		assertThat(api.post("/api/v1/webhook-deliveries/" + delivery.get("id").asString() + "/replay", theirs.bearer(),
				Map.of())).hasStatus(404);
		assertThat(api.body(api.get("/api/v1/webhook-endpoints", theirs.bearer()))).isEmpty();
		assertThat(api.body(api.get("/api/v1/webhook-deliveries", theirs.bearer()))).isEmpty();
		assertThat(api.get("/api/v1/webhook-endpoints", null)).hasStatus(401);
	}

	@Test
	void deletingAnEndpointCancelsWhatWasWaitingForIt() {
		Session s = api.signup();
		JsonNode endpoint = register(s, receiver.url());
		String id = endpoint.get("id").asString();
		api.post("/api/v1/webhook-endpoints/" + id + "/test", s.bearer(), Map.of());

		assertThat(api.delete("/api/v1/webhook-endpoints/" + id, s.bearer())).hasStatus(204);
		dispatchAll();

		assertThat(receiver.hits).isEmpty();
		assertThat(jdbc.queryForObject("SELECT status FROM webhook_deliveries WHERE endpoint_id = ?::uuid", String.class, id))
			.isEqualTo("CANCELLED");
		assertThat(api.body(api.get("/api/v1/webhook-endpoints", s.bearer()))).isEmpty();
	}

	@Test
	void unknownEventTypesAndTooManyEndpointsAreRejected() {
		Session s = api.signup();
		var bad = api.post("/api/v1/webhook-endpoints", s.bearer(), Map.of("url", receiver.url(), "eventTypes", List.of("payment.exploded")));
		assertThat(bad).hasStatus(400);
		assertThat(api.body(bad).get("code").asString()).isEqualTo("invalid_event_type");
		for (int i = 0; i < properties.maxEndpointsPerMerchant(); i++) {
			assertThat(api.post("/api/v1/webhook-endpoints", s.bearer(), Map.of("url", receiver.url()))).hasStatus(201);
		}
		assertThat(api.post("/api/v1/webhook-endpoints", s.bearer(), Map.of("url", receiver.url()))).hasStatus(409);
	}

}
